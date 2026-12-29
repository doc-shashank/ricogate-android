package com.ricogate.mcp.tunnel

import com.ricogate.mcp.service.TunnelDescriptor
import com.ricogate.mcp.service.TunnelMode
import com.ricogate.mcp.service.TunnelPolicy
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class TunnelRuntimeStatus {
    READY,
    RUNNING,
    AWAITING_LOGIN,
    NATIVE_LIB_NOT_BUNDLED,
    AAR_NOT_BUNDLED,
    UNAVAILABLE,
    RATE_LIMITED
}

data class TunnelSessionInfo(
    val status: TunnelRuntimeStatus,
    val mode: TunnelMode,
    val publicUrl: String? = null,
    val loginUrl: String? = null,
    val message: String = "",
    val retryAfterSeconds: Int? = null
)

interface TunnelProvider {
    fun descriptorFor(mode: TunnelMode): TunnelDescriptor
    fun probeAvailability(): TunnelRuntimeStatus
    fun start(
        mode: TunnelMode,
        localPort: Int,
        stateDirPath: String,
        userTokenOrAuth: String? = null
    ): TunnelSessionInfo
    fun stop()
}

/**
 * Tailscale tsnet Funnel (:443) BYO-account provider.
 *
 * Primary path: loads build-time `libtsnet_tunnel.so` (`Go -buildmode=c-shared` + thin C JNI
 * in `tunnel-go/`, zero `gomobile` dependency) via [TsnetNativeBridge], returning a clean
 * [TunnelRuntimeStatus.NATIVE_LIB_NOT_BUNDLED] fallback when not compiled yet.
 *
 * Legacy compatibility: if [aarClassName] is explicitly supplied, probes that class via
 * reflection and returns [TunnelRuntimeStatus.AAR_NOT_BUNDLED] when absent.
 */
class TsnetTunnelProvider(
    private val nativeLibName: String = TsnetNativeBridge.DEFAULT_LIB_NAME,
    private val bridgeBackend: TsnetBridgeBackend? = null,
    private val aarClassName: String? = null
) : TunnelProvider {
    private var activeNativeRunning = false
    private var activeLegacyBridgeInstance: Any? = null

    override fun descriptorFor(mode: TunnelMode): TunnelDescriptor =
        TunnelPolicy.describe(TunnelMode.TSNET_FUNNEL)

    override fun probeAvailability(): TunnelRuntimeStatus {
        if (aarClassName != null) {
            return try {
                Class.forName(aarClassName)
                TunnelRuntimeStatus.READY
            } catch (_: Throwable) {
                TunnelRuntimeStatus.AAR_NOT_BUNDLED
            }
        }
        val available = bridgeBackend?.isLoaded() ?: TsnetNativeBridge.tryLoad(nativeLibName)
        return if (available) TunnelRuntimeStatus.READY else TunnelRuntimeStatus.NATIVE_LIB_NOT_BUNDLED
    }

    override fun start(
        mode: TunnelMode,
        localPort: Int,
        stateDirPath: String,
        userTokenOrAuth: String?
    ): TunnelSessionInfo {
        TunnelPolicy.validateUserConfig(TunnelMode.TSNET_FUNNEL, userTokenOrAuth)
        if (aarClassName != null) {
            return startLegacyAar(localPort, stateDirPath, userTokenOrAuth)
        }

        val backend = bridgeBackend ?: TsnetNativeBridge
        val loaded = if (bridgeBackend != null) {
            bridgeBackend.isLoaded()
        } else {
            TsnetNativeBridge.tryLoad(nativeLibName)
        }
        if (!loaded) {
            return TunnelSessionInfo(
                status = TunnelRuntimeStatus.NATIVE_LIB_NOT_BUNDLED,
                mode = TunnelMode.TSNET_FUNNEL,
                message = "lib$nativeLibName.so is not bundled yet. Build tunnel-go/ with build-so.ps1 -> app/src/main/jniLibs/<abi>/lib$nativeLibName.so."
            )
        }

        return try {
            val errMsg = backend.start(
                stateDir = stateDirPath,
                hostname = "ricogate-android",
                authKey = userTokenOrAuth.orEmpty(),
                targetAddr = "127.0.0.1:$localPort"
            )
            if (errMsg.isNotBlank()) {
                return TunnelSessionInfo(
                    status = TunnelRuntimeStatus.UNAVAILABLE,
                    mode = TunnelMode.TSNET_FUNNEL,
                    message = "tsnet startup failed: $errMsg"
                )
            }
            activeNativeRunning = true
            pollStatus()
        } catch (e: Throwable) {
            TunnelSessionInfo(
                status = TunnelRuntimeStatus.UNAVAILABLE,
                mode = TunnelMode.TSNET_FUNNEL,
                message = "tsnet JNI call failed: ${e.message}"
            )
        }
    }

    fun pollStatus(): TunnelSessionInfo {
        val backend = bridgeBackend ?: TsnetNativeBridge
        if (!activeNativeRunning && bridgeBackend == null) {
            return TunnelSessionInfo(
                status = TunnelRuntimeStatus.UNAVAILABLE,
                mode = TunnelMode.TSNET_FUNNEL,
                message = "tsnet tunnel is not running"
            )
        }
        return try {
            val publicUrl = backend.publicUrl().trim()
            val authUrl = backend.authUrl().trim()
            val lastErr = backend.lastError().trim()
            when {
                publicUrl.isNotEmpty() -> TunnelSessionInfo(
                    status = TunnelRuntimeStatus.RUNNING,
                    mode = TunnelMode.TSNET_FUNNEL,
                    publicUrl = publicUrl,
                    message = "Tailscale tsnet Funnel (:443) active"
                )
                lastErr.isNotEmpty() -> TunnelSessionInfo(
                    status = TunnelRuntimeStatus.UNAVAILABLE,
                    mode = TunnelMode.TSNET_FUNNEL,
                    message = "tsnet Funnel error: $lastErr"
                )
                else -> TunnelSessionInfo(
                    status = TunnelRuntimeStatus.AWAITING_LOGIN,
                    mode = TunnelMode.TSNET_FUNNEL,
                    loginUrl = authUrl.ifEmpty { null },
                    message = "Sign in with your own Tailscale account to enable Funnel (:443)"
                )
            }
        } catch (e: Throwable) {
            TunnelSessionInfo(
                status = TunnelRuntimeStatus.UNAVAILABLE,
                mode = TunnelMode.TSNET_FUNNEL,
                message = "tsnet status poll failed: ${e.message}"
            )
        }
    }

    private fun startLegacyAar(
        localPort: Int,
        stateDirPath: String,
        userTokenOrAuth: String?
    ): TunnelSessionInfo {
        val className = aarClassName!!
        val bridgeClass = try {
            Class.forName(className)
        } catch (_: Throwable) {
            return TunnelSessionInfo(
                status = TunnelRuntimeStatus.AAR_NOT_BUNDLED,
                mode = TunnelMode.TSNET_FUNNEL,
                message = "Legacy tsnet AAR bridge ($className) is not bundled."
            )
        }
        return try {
            val instance = bridgeClass.getDeclaredConstructor().newInstance()
            val startMethod = bridgeClass.getMethod(
                "start",
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java
            )
            startMethod.invoke(
                instance,
                stateDirPath,
                "ricogate-android",
                userTokenOrAuth.orEmpty(),
                "127.0.0.1:$localPort"
            )
            activeLegacyBridgeInstance = instance
            val publicUrl = (bridgeClass.getMethod("publicURL").invoke(instance) as? String).orEmpty()
            val authUrl = (bridgeClass.getMethod("authURL").invoke(instance) as? String).orEmpty()
            if (publicUrl.isNotEmpty()) {
                TunnelSessionInfo(
                    status = TunnelRuntimeStatus.RUNNING,
                    mode = TunnelMode.TSNET_FUNNEL,
                    publicUrl = publicUrl,
                    message = "Tailscale tsnet Funnel (:443) active"
                )
            } else {
                TunnelSessionInfo(
                    status = TunnelRuntimeStatus.AWAITING_LOGIN,
                    mode = TunnelMode.TSNET_FUNNEL,
                    loginUrl = authUrl.ifEmpty { null },
                    message = "Sign in with your own Tailscale account to enable Funnel (:443)"
                )
            }
        } catch (e: Exception) {
            TunnelSessionInfo(
                status = TunnelRuntimeStatus.UNAVAILABLE,
                mode = TunnelMode.TSNET_FUNNEL,
                message = "tsnet startup failed: ${e.message}"
            )
        }
    }

    override fun stop() {
        if (activeNativeRunning) {
            try {
                (bridgeBackend ?: TsnetNativeBridge).stop()
            } catch (_: Throwable) {
            } finally {
                activeNativeRunning = false
            }
        }
        val inst = activeLegacyBridgeInstance ?: return
        try {
            inst::class.java.getMethod("stop").invoke(inst)
        } catch (_: Exception) {
        } finally {
            activeLegacyBridgeInstance = null
        }
    }
}

/**
 * Cloudflare Tunnel provider (Named BYO Token + Dev/Testing Only Quick Tunnel).
 * Never downloads cloudflared at runtime — requires optional build-time `jniLibs/arm64-v8a/libcloudflared.so`
 * on the `direct` flavor only. Enforces TunnelPolicy ToS checks and 429/1015 Retry-After backoff.
 */
class CloudflareTunnelProvider(
    private val nativeLibDirPath: String? = null,
    private val allowBundledCloudflared: Boolean = false
) : TunnelProvider {
    @Volatile
    private var process: Process? = null
    private var readerThread: Thread? = null

    override fun descriptorFor(mode: TunnelMode): TunnelDescriptor =
        TunnelPolicy.describe(mode)

    override fun probeAvailability(): TunnelRuntimeStatus {
        if (!allowBundledCloudflared || nativeLibDirPath.isNullOrBlank()) {
            return TunnelRuntimeStatus.UNAVAILABLE
        }
        val bin = java.io.File(nativeLibDirPath, "libcloudflared.so")
        return if (bin.exists() && bin.canExecute()) TunnelRuntimeStatus.READY else TunnelRuntimeStatus.UNAVAILABLE
    }

    override fun start(
        mode: TunnelMode,
        localPort: Int,
        stateDirPath: String,
        userTokenOrAuth: String?
    ): TunnelSessionInfo {
        TunnelPolicy.validateUserConfig(mode, userTokenOrAuth)
        val desc = descriptorFor(mode)
        if (probeAvailability() != TunnelRuntimeStatus.READY) {
            return TunnelSessionInfo(
                status = TunnelRuntimeStatus.UNAVAILABLE,
                mode = mode,
                message = if (!allowBundledCloudflared) {
                    "Bundled cloudflared is disabled on the Play flavor. Use Tailscale tsnet Funnel."
                } else {
                    "Build-time jniLibs/arm64-v8a/libcloudflared.so not present (runtime downloads are forbidden)."
                }
            )
        }
        stop()
        val bin = java.io.File(nativeLibDirPath!!, "libcloudflared.so")
        val cmd = when (mode) {
            TunnelMode.CLOUDFLARE_NAMED -> listOf(
                bin.absolutePath, "tunnel", "--no-autoupdate", "run", "--token", userTokenOrAuth!!.trim()
            )
            TunnelMode.CLOUDFLARE_QUICK_DEV -> listOf(
                bin.absolutePath, "tunnel", "--no-autoupdate", "--url", "http://127.0.0.1:$localPort"
            )
            TunnelMode.TSNET_FUNNEL -> throw IllegalArgumentException("Use TsnetTunnelProvider for TSNET_FUNNEL")
        }
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            process = proc
            val recentLines = CopyOnWriteArrayList<String>()
            val resolvedLatch = CountDownLatch(1)

            val thread = Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            recentLines.add(line)
                            if (recentLines.size > 200) recentLines.removeAt(0)
                            if (QUICK_TUNNEL_URL_RE.containsMatchIn(line) ||
                                RATE_LIMIT_RE.containsMatchIn(line) ||
                                (mode == TunnelMode.CLOUDFLARE_NAMED && line.contains("Registered tunnel connection", ignoreCase = true))
                            ) {
                                resolvedLatch.countDown()
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    resolvedLatch.countDown()
                }
            }, "ricogate-cloudflared-drain").apply {
                isDaemon = true
                start()
            }
            readerThread = thread

            resolvedLatch.await(15, TimeUnit.SECONDS)
            val parsed = parseOutputForSession(mode, recentLines.toList())
            if (parsed.status != TunnelRuntimeStatus.UNAVAILABLE) {
                parsed
            } else if (proc.isAlive) {
                TunnelSessionInfo(
                    status = TunnelRuntimeStatus.RUNNING,
                    mode = mode,
                    message = "${desc.label} running${if (desc.isDevOnly) " (SSE unsupported)" else ""}"
                )
            } else {
                TunnelSessionInfo(
                    status = TunnelRuntimeStatus.UNAVAILABLE,
                    mode = mode,
                    message = recentLines.lastOrNull() ?: "cloudflared exited unexpectedly"
                )
            }
        } catch (e: Exception) {
            val retryAfter = TunnelPolicy.extractCloudflareRetryAfterSeconds(e.message.orEmpty())
            TunnelSessionInfo(
                status = if (retryAfter != null) TunnelRuntimeStatus.RATE_LIMITED else TunnelRuntimeStatus.UNAVAILABLE,
                mode = mode,
                message = "Cloudflare tunnel failed: ${e.message}",
                retryAfterSeconds = retryAfter
            )
        }
    }

    override fun stop() {
        val proc = process
        process = null
        if (proc != null) {
            try {
                proc.destroy()
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            } catch (_: Exception) {
                runCatching { proc.destroyForcibly() }
            }
        }
        readerThread = null
    }

    companion object {
        private val QUICK_TUNNEL_URL_RE = Regex("""https://[a-zA-Z0-9-]+\.trycloudflare\.com""")
        private val RATE_LIMIT_RE = Regex("""(?i)\b(?:429|1015|rate[- ]?limit|retry[- ]?after)\b""")

        fun parseOutputForSession(mode: TunnelMode, lines: List<String>): TunnelSessionInfo {
            val desc = TunnelPolicy.describe(mode)
            for (line in lines) {
                val urlMatch = QUICK_TUNNEL_URL_RE.find(line)
                if (urlMatch != null) {
                    val url = urlMatch.value
                    return TunnelSessionInfo(
                        status = TunnelRuntimeStatus.RUNNING,
                        mode = mode,
                        publicUrl = url,
                        message = "${desc.label} active at $url${if (desc.isDevOnly) " (SSE unsupported)" else ""}"
                    )
                }
            }
            for (line in lines) {
                if (RATE_LIMIT_RE.containsMatchIn(line)) {
                    val retryAfter = TunnelPolicy.extractCloudflareRetryAfterSeconds(line) ?: 60
                    return TunnelSessionInfo(
                        status = TunnelRuntimeStatus.RATE_LIMITED,
                        mode = mode,
                        message = "Cloudflare rate-limited (retry after ${retryAfter}s)",
                        retryAfterSeconds = retryAfter
                    )
                }
            }
            if (mode == TunnelMode.CLOUDFLARE_NAMED &&
                lines.any { it.contains("Registered tunnel connection", ignoreCase = true) }
            ) {
                return TunnelSessionInfo(
                    status = TunnelRuntimeStatus.RUNNING,
                    mode = mode,
                    message = "${desc.label} connected"
                )
            }
            return TunnelSessionInfo(
                status = TunnelRuntimeStatus.UNAVAILABLE,
                mode = mode,
                message = lines.lastOrNull() ?: "Cloudflare tunnel did not report a public URL"
            )
        }
    }
}
