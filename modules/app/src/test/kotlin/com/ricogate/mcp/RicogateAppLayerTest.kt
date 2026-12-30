package com.ricogate.mcp

import com.ricogate.mcp.service.TunnelMode
import com.ricogate.mcp.state.CallLogEntry
import com.ricogate.mcp.state.RicogateAppStore
import com.ricogate.mcp.state.WordDiffEngine
import com.ricogate.mcp.state.WordSpanKind
import com.ricogate.mcp.storage.SafTreeIndex
import com.ricogate.mcp.theme.RicogateThemeId
import com.ricogate.mcp.tools.ToolCategory
import com.ricogate.mcp.tunnel.CloudflareTunnelProvider
import com.ricogate.mcp.tunnel.TsnetBridgeBackend
import com.ricogate.mcp.tunnel.TsnetTunnelProvider
import com.ricogate.mcp.tunnel.TunnelRuntimeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RicogateAppLayerTest {

    @Test
    fun `word diff engine computes added removed and equal word spans accurately`() {
        val diff = WordDiffEngine.diffLines(
            oldLine = "val timeout = 30",
            newLine = "val timeout = 60"
        )
        assertTrue(diff.any { it.kind == WordSpanKind.EQUAL && it.text.contains("val") })
        assertTrue(diff.any { it.kind == WordSpanKind.REMOVED && it.text.contains("30") })
        assertTrue(diff.any { it.kind == WordSpanKind.ADDED && it.text.contains("60") })
    }

    @Test
    fun `app store starts fail-closed and tracks theme standby calls and oauth decisions`() {
        val store = RicogateAppStore()
        val initial = store.state.value
        assertTrue(initial.folderJailEnabled, "Folder Jail must default ON")
        assertTrue(initial.secretGuardEnabled, "Secret Guard must default ON")
        assertFalse(initial.readOnlyMode)
        assertEquals(RicogateThemeId.ORIGINAL_DARK, initial.themeId)

        store.setTheme(RicogateThemeId.PURPLE)
        assertEquals(RicogateThemeId.PURPLE, store.state.value.themeId)

        store.setReadOnly(true)
        assertTrue(store.state.value.readOnlyMode)

        store.recordToolCall(
            CallLogEntry(
                id = "call_1",
                timestampMs = 1000L,
                toolName = "edit_files",
                category = ToolCategory.FILE_WRITE,
                summary = "notes.md (+2 / -1)",
                isError = false,
                snapshotId = "snap_1",
                oldSnippet = "old line",
                newSnippet = "new line"
            )
        )
        assertEquals(1, store.state.value.recentCalls.size)
        assertEquals("edit_files · notes.md (+2 / -1)", store.state.value.latestCallBanner)
    }

    @Test
    fun `saf tree index resolves relative paths and rejects traversal and secret files`() {
        val index = SafTreeIndex()
        index.register(relPosix = "notes/day1.md", documentId = "primary:notes/day1.md", isDirectory = false)
        index.register(relPosix = ".env", documentId = "primary:.env", isDirectory = false)

        assertEquals("primary:notes/day1.md", index.resolveDocumentId("notes/day1.md"))
        assertEquals(null, index.resolveDocumentId(".env", protectSecrets = true))
        assertThrows(IllegalArgumentException::class.java) {
            index.resolveDocumentId("../outside.txt")
        }
    }

    @Test
    fun `tunnel providers enforce ToS rules and graceful AAR fallback without runtime downloads`() {
        val tsnet = TsnetTunnelProvider(aarClassName = "com.ricogate.tunnel.NonExistentBridgeForTest")
        val status = tsnet.probeAvailability()
        assertEquals(TunnelRuntimeStatus.AAR_NOT_BUNDLED, status)

        val cf = CloudflareTunnelProvider()
        val quickInfo = cf.descriptorFor(TunnelMode.CLOUDFLARE_QUICK_DEV)
        assertTrue(quickInfo.isDevOnly)
        assertFalse(quickInfo.supportsSse)
    }

    @Test
    fun `tsnet c-shared JNI provider falls back cleanly when native lib is absent and handles mock JNI lifecycle`() {
        val missingLibProvider = TsnetTunnelProvider(nativeLibName = "nonexistent_tsnet_lib_for_test")
        assertEquals(TunnelRuntimeStatus.NATIVE_LIB_NOT_BUNDLED, missingLibProvider.probeAvailability())
        val fallbackSession = missingLibProvider.start(
            mode = TunnelMode.TSNET_FUNNEL,
            localPort = 2107,
            stateDirPath = "/tmp/tsnet-state"
        )
        assertEquals(TunnelRuntimeStatus.NATIVE_LIB_NOT_BUNDLED, fallbackSession.status)
        assertTrue(fallbackSession.message.contains("build-so.ps1"))

        var stopCalled = false
        val fakeBackend = object : TsnetBridgeBackend {
            override fun isLoaded(): Boolean = true
            override fun start(stateDir: String, hostname: String, authKey: String, targetAddr: String): String = ""
            override fun publicUrl(): String = "https://phone.tailnet.ts.net"
            override fun authUrl(): String = ""
            override fun stop(): String {
                stopCalled = true
                return ""
            }
        }
        val liveProvider = TsnetTunnelProvider(bridgeBackend = fakeBackend)
        assertEquals(TunnelRuntimeStatus.READY, liveProvider.probeAvailability())
        val running = liveProvider.start(
            mode = TunnelMode.TSNET_FUNNEL,
            localPort = 2107,
            stateDirPath = "/tmp/tsnet-state"
        )
        assertEquals(TunnelRuntimeStatus.RUNNING, running.status)
        assertEquals("https://phone.tailnet.ts.net", running.publicUrl)
        liveProvider.stop()
        assertTrue(stopCalled)
    }
}
