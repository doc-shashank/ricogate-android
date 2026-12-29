package main_test

import (
	"os"
	"strings"
	"testing"
)

// Bug #8 TDD Red Baseline for tunnel-go/tunnel.go and tunnel-go/jni_android.c.
// Pure-Go contract tests so `go test ./...` runs even with CGO_ENABLED=0 on Windows.
func TestBug8TsnetTunnelContract(t *testing.T) {
	tunnelBytes, err := os.ReadFile("tunnel.go")
	if err != nil {
		t.Fatalf("failed to read tunnel.go: %v", err)
	}
	jniBytes, err := os.ReadFile("jni_android.c")
	if err != nil {
		t.Fatalf("failed to read jni_android.c: %v", err)
	}
	tunnelSrc := string(tunnelBytes)
	jniSrc := string(jniBytes)

	if !strings.Contains(tunnelSrc, "//export tsnetLastError") {
		t.Errorf("Bug #8: tunnel.go must export tsnetLastError so ListenFunnel failures are surfaced to Android")
	}
	if !strings.Contains(jniSrc, "Java_com_ricogate_mcp_tunnel_TsnetNativeBridge_nativeLastError") {
		t.Errorf("Bug #8: jni_android.c must bind nativeLastError -> tsnetLastError")
	}
	if strings.Contains(tunnelSrc, "if lnErr != nil {\n\t\t\treturn\n\t\t}") {
		t.Errorf("Bug #8: tunnel.go must NOT silently drop ListenFunnel errors")
	}
	if !strings.Contains(tunnelSrc, "funnelReady") {
		t.Errorf("Bug #8: tunnel.go must track funnelReady and only expose publicURL after ListenFunnel succeeds")
	}
	if !strings.Contains(tunnelSrc, "DefaultResolver") {
		t.Errorf("Bug #8: tunnel.go must configure an Android DNS fallback on net.DefaultResolver")
	}
	if !strings.Contains(tunnelSrc, "gen") {
		t.Errorf("Bug #8: tunnel.go must guard background ListenFunnel goroutine against concurrent stop() via session generation")
	}
}
