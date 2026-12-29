// Package main builds a standard Go `-buildmode=c-shared` Android shared library
// (`libtsnet_tunnel.so`) with an in-package C JNI bridge (`jni_android.c`) exposing a
// Bring-Your-Own-Account Tailscale tsnet Funnel (:443) reverse proxy to the local
// Ricogate MCP Ktor server (127.0.0.1:2107).
//
// Zero experimental `gomobile` dependency — compiled directly with stable Go + Android NDK.
// See build-so.ps1 / build-so.sh.
package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"runtime"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

func init() {
	// Android apps do not have /etc/resolv.conf; configure an Android-safe DNS fallback on net.DefaultResolver
	// so Tailscale control-plane lookups succeed when CGO DNS or resolv.conf is unavailable.
	if runtime.GOOS == "android" {
		if _, err := os.Stat("/etc/resolv.conf"); err != nil {
			net.DefaultResolver = &net.Resolver{
				PreferGo: true,
				Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
					d := net.Dialer{Timeout: 5 * time.Second}
					conn, dialErr := d.DialContext(ctx, "udp", "1.1.1.1:53")
					if dialErr == nil {
						return conn, nil
					}
					return d.DialContext(ctx, "udp", "8.8.8.8:53")
				},
			}
		}
	}
}

type tsnetBridge struct {
	mu          sync.Mutex
	server      *tsnet.Server
	httpSrv     *http.Server
	listener    net.Listener
	publicURL   string
	authURL     string
	lastErr     string
	funnelReady bool
	gen         uint64
	cancel      context.CancelFunc
}

var globalBridge = &tsnetBridge{}

func goStr(cstr *C.char) string {
	if cstr == nil {
		return ""
	}
	return C.GoString(cstr)
}

func (b *tsnetBridge) start(stateDir, hostname, authKey, targetAddr string) error {
	b.mu.Lock()
	defer b.mu.Unlock()

	if b.server != nil {
		return nil
	}
	hostname = strings.TrimSpace(hostname)
	if hostname == "" {
		hostname = "ricogate-android"
	}
	targetAddr = strings.TrimSpace(targetAddr)
	if targetAddr == "" {
		targetAddr = "127.0.0.1:2107"
	}

	targetURL, err := url.Parse("http://" + targetAddr)
	if err != nil {
		return fmt.Errorf("invalid targetAddr %q: %w", targetAddr, err)
	}

	s := &tsnet.Server{
		Dir:      stateDir,
		Hostname: hostname,
		AuthKey:  strings.TrimSpace(authKey),
	}

	ctx, cancel := context.WithCancel(context.Background())
	b.gen++
	myGen := b.gen
	b.server = s
	b.cancel = cancel
	b.publicURL = ""
	b.authURL = ""
	b.lastErr = ""
	b.funnelReady = false

	lc, err := s.LocalClient()
	if err != nil {
		cancel()
		_ = s.Close()
		b.server = nil
		b.cancel = nil
		b.lastErr = fmt.Sprintf("tsnet LocalClient failed: %v", err)
		return fmt.Errorf("tsnet LocalClient failed: %w", err)
	}

	// Poll status briefly to capture interactive AuthURL if user needs to sign in.
	// Do NOT expose publicURL until ListenFunnel("tcp", ":443") succeeds.
	statusCtx, statusCancel := context.WithTimeout(ctx, 15*time.Second)
	defer statusCancel()

	var candidateDNS string
statusLoop:
	for {
		st, stErr := lc.StatusWithoutPeers(statusCtx)
		if stErr == nil && st != nil {
			if st.AuthURL != "" {
				b.authURL = st.AuthURL
				break statusLoop
			}
			if st.BackendState == "Running" && st.Self != nil && st.Self.DNSName != "" {
				candidateDNS = strings.TrimSuffix(st.Self.DNSName, ".")
				break statusLoop
			}
		}
		select {
		case <-statusCtx.Done():
			break statusLoop
		case <-time.After(350 * time.Millisecond):
		}
	}

	proxy := httputil.NewSingleHostReverseProxy(targetURL)
	proxy.FlushInterval = 100 * time.Millisecond // preserve SSE / Streamable HTTP streaming

	httpSrv := &http.Server{
		Handler:           proxy,
		ReadHeaderTimeout: 30 * time.Second,
	}
	b.httpSrv = httpSrv

	go func(sessionGen uint64, initialDNS string) {
		ln, lnErr := s.ListenFunnel("tcp", ":443")
		if lnErr != nil {
			b.mu.Lock()
			if b.gen == sessionGen && ctx.Err() == nil {
				b.lastErr = fmt.Sprintf("ListenFunnel(:443) failed: %v", lnErr)
				b.funnelReady = false
				b.publicURL = ""
			}
			b.mu.Unlock()
			return
		}

		b.mu.Lock()
		if ctx.Err() != nil || b.gen != sessionGen {
			b.mu.Unlock()
			_ = ln.Close()
			return
		}

		dns := initialDNS
		if dns == "" {
			if st, err := lc.StatusWithoutPeers(ctx); err == nil && st != nil && st.Self != nil && st.Self.DNSName != "" {
				dns = strings.TrimSuffix(st.Self.DNSName, ".")
			}
		}
		b.listener = ln
		b.funnelReady = true
		b.authURL = ""
		b.lastErr = ""
		if dns != "" {
			b.publicURL = "https://" + dns
		}
		b.mu.Unlock()

		if serveErr := httpSrv.Serve(ln); serveErr != nil && serveErr != http.ErrServerClosed {
			b.mu.Lock()
			if b.gen == sessionGen && ctx.Err() == nil {
				b.lastErr = fmt.Sprintf("Funnel HTTP serve failed: %v", serveErr)
				b.funnelReady = false
				b.publicURL = ""
			}
			b.mu.Unlock()
		}
	}(myGen, candidateDNS)

	return nil
}

func (b *tsnetBridge) getPublicURL() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.funnelReady {
		return ""
	}
	return b.publicURL
}

func (b *tsnetBridge) getAuthURL() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.funnelReady {
		return ""
	}
	return b.authURL
}

func (b *tsnetBridge) getLastError() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.lastErr
}

func (b *tsnetBridge) stop() error {
	b.mu.Lock()
	defer b.mu.Unlock()

	b.gen++
	if b.cancel != nil {
		b.cancel()
		b.cancel = nil
	}
	if b.httpSrv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = b.httpSrv.Shutdown(ctx)
		cancel()
		b.httpSrv = nil
	}
	if b.listener != nil {
		_ = b.listener.Close()
		b.listener = nil
	}
	var closeErr error
	if b.server != nil {
		closeErr = b.server.Close()
		b.server = nil
	}
	b.publicURL = ""
	b.authURL = ""
	b.lastErr = ""
	b.funnelReady = false
	return closeErr
}

//export tsnetStart
func tsnetStart(stateDir *C.char, hostname *C.char, authKey *C.char, targetAddr *C.char) *C.char {
	if err := globalBridge.start(goStr(stateDir), goStr(hostname), goStr(authKey), goStr(targetAddr)); err != nil {
		return C.CString(err.Error())
	}
	return C.CString("")
}

//export tsnetPublicURL
func tsnetPublicURL() *C.char {
	return C.CString(globalBridge.getPublicURL())
}

//export tsnetAuthURL
func tsnetAuthURL() *C.char {
	return C.CString(globalBridge.getAuthURL())
}

//export tsnetLastError
func tsnetLastError() *C.char {
	return C.CString(globalBridge.getLastError())
}

//export tsnetStop
func tsnetStop() *C.char {
	if err := globalBridge.stop(); err != nil {
		return C.CString(err.Error())
	}
	return C.CString("")
}

func main() {}
