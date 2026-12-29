package com.ricogate.mcp.tunnel

/**
 * Contract for the native Tailscale `tsnet` Funnel (:443) bridge.
 * Implemented in production by [TsnetNativeBridge] (JNI -> `libtsnet_tunnel.so`),
 * and injectable in JVM unit tests without requiring Android native libs.
 */
interface TsnetBridgeBackend {
    fun isLoaded(): Boolean
    fun start(stateDir: String, hostname: String, authKey: String, targetAddr: String): String
    fun publicUrl(): String
    fun authUrl(): String
    fun lastError(): String = ""
    fun stop(): String
}

/**
 * Thin JNI bridge into `app/src/main/jniLibs/<abi>/libtsnet_tunnel.so`
 * compiled via standard Go `-buildmode=c-shared` + Android NDK (no experimental `gomobile`).
 *
 * Zero runtime binary downloads: returns `false` from [tryLoad] when the native library
 * has not been built and packaged yet.
 */
object TsnetNativeBridge : TsnetBridgeBackend {
    const val DEFAULT_LIB_NAME = "tsnet_tunnel"

    @Volatile
    private var defaultLoadAttempted = false

    @Volatile
    private var defaultLoaded = false

    @Synchronized
    fun tryLoad(libName: String = DEFAULT_LIB_NAME): Boolean {
        if (libName == DEFAULT_LIB_NAME && defaultLoadAttempted) {
            return defaultLoaded
        }
        val ok = try {
            System.loadLibrary(libName)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (libName == DEFAULT_LIB_NAME) {
            defaultLoaded = ok
            defaultLoadAttempted = true
        }
        return ok
    }

    override fun isLoaded(): Boolean = tryLoad(DEFAULT_LIB_NAME)

    override fun start(stateDir: String, hostname: String, authKey: String, targetAddr: String): String =
        nativeStart(stateDir, hostname, authKey, targetAddr)

    override fun publicUrl(): String = nativePublicUrl()

    override fun authUrl(): String = nativeAuthUrl()

    override fun lastError(): String = nativeLastError()

    override fun stop(): String = nativeStop()

    @JvmStatic
    private external fun nativeStart(
        stateDir: String,
        hostname: String,
        authKey: String,
        targetAddr: String
    ): String

    @JvmStatic
    private external fun nativePublicUrl(): String

    @JvmStatic
    private external fun nativeAuthUrl(): String

    @JvmStatic
    private external fun nativeLastError(): String

    @JvmStatic
    private external fun nativeStop(): String
}
