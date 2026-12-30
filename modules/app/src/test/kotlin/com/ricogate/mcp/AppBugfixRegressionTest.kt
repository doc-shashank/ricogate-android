package com.ricogate.mcp

import com.ricogate.mcp.service.TunnelMode
import com.ricogate.mcp.storage.SafTreeIndex
import com.ricogate.mcp.tunnel.CloudflareTunnelProvider
import com.ricogate.mcp.tunnel.TsnetBridgeBackend
import com.ricogate.mcp.tunnel.TsnetTunnelProvider
import com.ricogate.mcp.tunnel.TunnelRuntimeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class AppBugfixRegressionTest {

    private fun resolveProjectRoot(): Path {
        var cur: Path? = Paths.get("").toAbsolutePath()
        while (cur != null) {
            if (Files.exists(cur.resolve("settings.gradle.kts"))) return cur
            cur = cur.parent
        }
        return Paths.get("").toAbsolutePath()
    }

    private fun resolveModule(name: String): Path {
        val root = resolveProjectRoot()
        val grouped = root.resolve("modules/$name")
        return if (Files.exists(grouped)) grouped else root.resolve(name)
    }

    private fun readFileText(path: Path): String = path.toFile().readText(Charsets.UTF_8)

    @Test
    fun `bug3 SafTreeIndex remove clears deleted path and SafWorkspaceFs supports full SAF write-back CRUD`() {
        val index = SafTreeIndex()
        index.register("notes/temp.md", "primary:notes/temp.md", isDirectory = false)
        assertEquals("primary:notes/temp.md", index.resolveDocumentId("notes/temp.md"))

        index.remove("notes/temp.md")
        assertNull(
            index.resolveDocumentId("notes/temp.md"),
            "SafTreeIndex.remove() must remove deleted document entries"
        )

        val safSrc = readFileText(
            resolveModule("app").resolve("src/main/java/com/ricogate/mcp/storage/SafWorkspaceFs.kt")
        )
        assertTrue(safSrc.contains("createDocument"), "SafWorkspaceFs must create new files/dirs via DocumentsContract.createDocument")
        assertTrue(safSrc.contains("deleteDocument"), "SafWorkspaceFs must delete files via DocumentsContract.deleteDocument")
        assertTrue(safSrc.contains("onFilesMutated"), "SafWorkspaceFs must implement WorkspaceFs.onFilesMutated for automatic write-back")
    }

    @Test
    fun `bug4 MainActivity Read-Only toggle does not double-flip via ACTION_TOGGLE_READ_ONLY`() {
        val appDir = resolveModule("app")
        val mainSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/MainActivity.kt"))
        val svcSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/service/McpForegroundService.kt"))

        assertFalse(
            mainSrc.contains("ACTION_TOGGLE_READ_ONLY"),
            "MainActivity must not call ACTION_TOGGLE_READ_ONLY after store.setReadOnly(enabled) (causes double-flip)"
        )
        assertTrue(
            svcSrc.contains("ACTION_SET_READ_ONLY"),
            "McpForegroundService must support explicit ACTION_SET_READ_ONLY for UI toggle synchronization"
        )
        assertTrue(
            svcSrc.contains("readOnlyProvider"),
            "McpForegroundService must pass dynamic readOnlyProvider to WorkspaceRuntime"
        )
    }

    @Test
    fun `bug5 Direct FS UI dispatches ACTION_SET_DIRECT_PATH and MainActivity refreshes permissions on resume`() {
        val appDir = resolveModule("app")
        val mainSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/MainActivity.kt"))
        val screenSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/ui/screens/RicogateAppScreen.kt"))

        assertTrue(
            mainSrc.contains("ACTION_SET_DIRECT_PATH"),
            "MainActivity must wire Direct FS folder selection to McpForegroundService.ACTION_SET_DIRECT_PATH"
        )
        assertTrue(
            mainSrc.contains("onResume") || mainSrc.contains("ON_RESUME"),
            "MainActivity must refresh hasAllFilesAccess and battery exemption state on resume"
        )
        assertTrue(
            screenSrc.contains("Direct FS") && screenSrc.contains("onSelectDirectPath"),
            "RicogateAppScreen must expose a Direct FS path selection callback"
        )
    }

    @Test
    fun `bug7 McpForegroundService guards start-stop concurrency and avoids duplicate onDestroy teardown`() {
        val appDir = resolveModule("app")
        val svcSrc = readFileText(
            appDir.resolve("src/main/java/com/ricogate/mcp/service/McpForegroundService.kt")
        )
        assertTrue(
            svcSrc.contains("Mutex"),
            "McpForegroundService must guard start/stop transitions with a Mutex to prevent port 2107 double-bind"
        )
        assertTrue(
            svcSrc.contains("latestUnreverted"),
            "McpForegroundService.performUndo must advance via snapshotStore.latestUnreverted()"
        )
        val notifSrc = readFileText(
            appDir.resolve("src/main/java/com/ricogate/mcp/service/NotificationController.kt")
        )
        assertTrue(
            notifSrc.contains("getForegroundService") || notifSrc.contains("BroadcastReceiver"),
            "Notification actions must avoid raw PendingIntent.getService background start crashes on Android 8+"
        )
    }

    @Test
    fun `bug8 TsnetTunnelProvider pollStatus transitions AWAITING_LOGIN to RUNNING and surfaces lastError`() {
        var curPublic = ""
        var curAuth = "https://login.tailscale.com/a/abc123"
        var curErr = ""

        val fakeBackend = object : TsnetBridgeBackend {
            override fun isLoaded(): Boolean = true
            override fun start(stateDir: String, hostname: String, authKey: String, targetAddr: String): String = ""
            override fun publicUrl(): String = curPublic
            override fun authUrl(): String = curAuth
            override fun lastError(): String = curErr
            override fun stop(): String = ""
        }

        val provider = TsnetTunnelProvider(bridgeBackend = fakeBackend)
        val initial = provider.start(TunnelMode.TSNET_FUNNEL, 2107, "/tmp/tsnet")
        assertEquals(TunnelRuntimeStatus.AWAITING_LOGIN, initial.status)
        assertEquals("https://login.tailscale.com/a/abc123", initial.loginUrl)

        // Simulate user completing Tailscale login and Funnel :443 binding
        curAuth = ""
        curPublic = "https://ricogate-android.tailnet.ts.net"
        val afterLogin = provider.pollStatus()
        assertEquals(
            TunnelRuntimeStatus.RUNNING,
            afterLogin.status,
            "pollStatus() must transition from AWAITING_LOGIN to RUNNING once publicUrl becomes available"
        )
        assertEquals("https://ricogate-android.tailnet.ts.net", afterLogin.publicUrl)

        // Simulate background ListenFunnel failure
        curPublic = ""
        curErr = "funnel not enabled on tailnet"
        val failed = provider.pollStatus()
        assertEquals(TunnelRuntimeStatus.UNAVAILABLE, failed.status)
        assertTrue(
            failed.message.contains("funnel not enabled", ignoreCase = true),
            "pollStatus() must surface background ListenFunnel errors, got: ${failed.message}"
        )
    }

    @Test
    fun `bug8 tunnel-go bridge gates publicURL on ListenFunnel exports tsnetLastError and handles Android DNS`() {
        val tunnelDir = resolveModule("tunnel-go")
        val goSrc = readFileText(tunnelDir.resolve("tunnel.go"))
        val jniSrc = readFileText(tunnelDir.resolve("jni_android.c"))

        assertTrue(goSrc.contains("//export tsnetLastError"), "tunnel.go must export tsnetLastError for Funnel failure reporting")
        assertTrue(jniSrc.contains("nativeLastError"), "jni_android.c must bind nativeLastError")
        assertTrue(goSrc.contains("funnelReady"), "tunnel.go must gate publicURL on ListenFunnel readiness")
        assertTrue(goSrc.contains("DefaultResolver"), "tunnel.go must configure an Android-safe DNS fallback resolver")
    }

    @Test
    fun `bug9 CloudflareTunnelProvider parses Quick Tunnel URL and 429-1015 Retry-After logs`() {
        val quickLogs = listOf(
            "2026-12-29T08:00:00Z INF Requesting new quick Tunnel on trycloudflare.com...",
            "2026-12-29T08:00:02Z INF +------------------------------------------------------------+",
            "2026-12-29T08:00:02Z INF |  https://vivid-fox-1234.trycloudflare.com                 |",
            "2026-12-29T08:00:02Z INF +------------------------------------------------------------+"
        )
        val quickSession = CloudflareTunnelProvider.parseOutputForSession(TunnelMode.CLOUDFLARE_QUICK_DEV, quickLogs)
        assertEquals(TunnelRuntimeStatus.RUNNING, quickSession.status)
        assertEquals("https://vivid-fox-1234.trycloudflare.com", quickSession.publicUrl)

        val rateLimitLogs = listOf(
            "2026-12-29T08:00:01Z ERR error code: 1015 Retry-After: 90"
        )
        val rateLimited = CloudflareTunnelProvider.parseOutputForSession(TunnelMode.CLOUDFLARE_QUICK_DEV, rateLimitLogs)
        assertEquals(TunnelRuntimeStatus.RATE_LIMITED, rateLimited.status)
        assertEquals(90, rateLimited.retryAfterSeconds)
    }

    @Test
    fun `bug9 direct flavor enables native library extraction while play flavor stays clean`() {
        val appDir = resolveModule("app")
        val directManifest = readFileText(appDir.resolve("src/direct/AndroidManifest.xml"))
        val gradleSrc = readFileText(appDir.resolve("build.gradle.kts"))

        assertTrue(
            directManifest.contains("extractNativeLibs=\"true\"") || gradleSrc.contains("useLegacyPackaging"),
            "Direct flavor must enable native lib extraction so bundled libcloudflared.so exists in nativeLibraryDir"
        )
    }

    @Test
    fun `bug14 settings and SAF tree URI persist via SettingsStore and apply live while server runs`() {
        val appDir = resolveModule("app")
        val settingsFile = appDir.resolve("src/main/java/com/ricogate/mcp/storage/SettingsStore.kt")
        assertTrue(
            Files.exists(settingsFile),
            "SettingsStore.kt must exist to persist theme, tunnel mode, standby timeout, and SAF URI across restarts"
        )
        val svcSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/service/McpForegroundService.kt"))
        assertTrue(
            svcSrc.contains("serializeState") && svcSrc.contains("restoreState"),
            "McpForegroundService must persist and restore OAuthManager state across restarts"
        )
        assertTrue(
            svcSrc.contains("oldSnippet") && svcSrc.contains("newSnippet"),
            "McpForegroundService must forward oldSnippet/newSnippet into CallLogEntry for CallsTab word diffs"
        )
    }

    @Test
    fun `bugP1 OAuth notification PendingIntents avoid requestCode collisions`() {
        val notifSrc = readFileText(
            resolveModule("app").resolve("src/main/java/com/ricogate/mcp/service/NotificationController.kt")
        )
        assertFalse(
            notifSrc.contains("+ 1000") && notifSrc.contains("+ 2000"),
            "NotificationController must not use colliding hash+1000/hash+2000 PendingIntent requestCodes"
        )
    }

    @Test
    fun `bugP3 light theme dynamically updates system status and navigation bar appearance`() {
        val appDir = resolveModule("app")
        val themeSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/ui/theme/RicogateComposeTheme.kt"))
        val mainSrc = readFileText(appDir.resolve("src/main/java/com/ricogate/mcp/MainActivity.kt"))
        val combined = themeSrc + "\n" + mainSrc

        assertTrue(
            combined.contains("WindowInsetsControllerCompat") || combined.contains("isAppearanceLightStatusBars"),
            "Theme changes must dynamically update system bar colors and light/dark status bar icons"
        )
    }

    @Test
    fun `debug and release build types are separated for side-by-side install and R8 release shrinking`() {
        val appDir = resolveModule("app")
        val gradleSrc = readFileText(appDir.resolve("build.gradle.kts"))
        val mainManifest = readFileText(appDir.resolve("src/main/AndroidManifest.xml"))
        val debugStrings = readFileText(appDir.resolve("src/debug/res/values/strings.xml"))
        val proguardRules = readFileText(appDir.resolve("proguard-rules.pro"))

        assertTrue(gradleSrc.contains("applicationIdSuffix = \".debug\""), "debug buildType must set .debug applicationIdSuffix")
        assertTrue(gradleSrc.contains("versionNameSuffix = \"-debug\""), "debug buildType must set -debug versionNameSuffix")
        assertTrue(gradleSrc.contains("isMinifyEnabled = true"), "release buildType must enable R8 minification")
        assertTrue(gradleSrc.contains("isShrinkResources = true"), "release buildType must enable resource shrinking")
        assertTrue(mainManifest.contains("android:label=\"@string/app_name\""), "AndroidManifest must reference @string/app_name")
        assertTrue(mainManifest.contains("android:label=\"@string/tile_label\""), "RicogateTileService must reference @string/tile_label")
        assertTrue(debugStrings.contains("Debug"), "debug strings.xml must distinguish debug app/tile labels")
        assertTrue(proguardRules.contains("TsnetNativeBridge"), "proguard-rules.pro must keep TsnetNativeBridge JNI methods")
    }
}
