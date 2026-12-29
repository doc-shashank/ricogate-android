package com.ricogate.mcp.state

import com.ricogate.mcp.auth.PendingAuthRequest
import com.ricogate.mcp.service.TunnelMode
import com.ricogate.mcp.theme.RicogateThemeId
import com.ricogate.mcp.tools.ToolCategory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class WordSpanKind {
    EQUAL,
    REMOVED,
    ADDED
}

data class WordSpan(
    val kind: WordSpanKind,
    val text: String
)

object WordDiffEngine {
    private val TOKEN_REGEX = Regex("""\S+|\s+""")

    fun diffLines(oldLine: String, newLine: String): List<WordSpan> {
        if (oldLine == newLine) {
            return if (oldLine.isEmpty()) emptyList() else listOf(WordSpan(WordSpanKind.EQUAL, oldLine))
        }
        val a = TOKEN_REGEX.findAll(oldLine).map { it.value }.toList()
        val b = TOKEN_REGEX.findAll(newLine).map { it.value }.toList()

        val n = a.size
        val m = b.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                lcs[i][j] = if (a[i] == b[j]) {
                    lcs[i + 1][j + 1] + 1
                } else {
                    maxOf(lcs[i + 1][j], lcs[i][j + 1])
                }
            }
        }

        val raw = ArrayList<WordSpan>(n + m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> {
                    raw.add(WordSpan(WordSpanKind.EQUAL, a[i]))
                    i++
                    j++
                }
                lcs[i + 1][j] >= lcs[i][j + 1] -> {
                    raw.add(WordSpan(WordSpanKind.REMOVED, a[i]))
                    i++
                }
                else -> {
                    raw.add(WordSpan(WordSpanKind.ADDED, b[j]))
                    j++
                }
            }
        }
        while (i < n) raw.add(WordSpan(WordSpanKind.REMOVED, a[i++]))
        while (j < m) raw.add(WordSpan(WordSpanKind.ADDED, b[j++]))

        // Coalesce adjacent spans of the same kind
        val merged = ArrayList<WordSpan>(raw.size)
        for (span in raw) {
            if (merged.isNotEmpty() && merged.last().kind == span.kind) {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(WordSpan(span.kind, prev.text + span.text))
            } else {
                merged.add(span)
            }
        }
        return merged
    }
}

data class CallLogEntry(
    val id: String,
    val timestampMs: Long,
    val toolName: String,
    val category: ToolCategory,
    val summary: String,
    val isError: Boolean,
    val snapshotId: String? = null,
    val reverted: Boolean = false,
    val oldSnippet: String? = null,
    val newSnippet: String? = null
)

data class ConsoleLogEntry(
    val timestampMs: Long,
    val level: String,
    val message: String
)

data class RicogateUiState(
    val serverRunning: Boolean = false,
    val standbyPaused: Boolean = false,
    val activeWorkspaceId: String = "default",
    val activeWorkspaceName: String = "Android Workspace",
    val activeWorkspacePathLabel: String = "App Sandbox (Tap to pick SAF folder)",
    val storageModeLabel: String = "SAF (Scoped Tree)",
    val publicEndpointUrl: String = "http://127.0.0.1:2107/w/ws_default/mcp",
    val workspaceBearerToken: String = "",
    val tunnelMode: TunnelMode = TunnelMode.TSNET_FUNNEL,
    val tunnelStatusText: String = "Stopped",
    val tunnelAuthUrl: String? = null,
    val cloudflareNamedToken: String = "",
    val readOnlyMode: Boolean = false,
    val folderJailEnabled: Boolean = true,
    val secretGuardEnabled: Boolean = true,
    val standbyTimeoutMinutes: Int = 30,
    val themeId: RicogateThemeId = RicogateThemeId.ORIGINAL_DARK,
    val recentCalls: List<CallLogEntry> = emptyList(),
    val pendingOAuthRequests: List<PendingAuthRequest> = emptyList(),
    val consoleLogs: List<ConsoleLogEntry> = emptyList(),
    val latestCallBanner: String = "Idle — ready for Gemini @ connector"
)

class RicogateAppStore(
    initialState: RicogateUiState = RicogateUiState()
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<RicogateUiState> = _state.asStateFlow()

    fun setTheme(themeId: RicogateThemeId) {
        _state.update { it.copy(themeId = themeId) }
    }

    fun setReadOnly(enabled: Boolean) {
        _state.update { it.copy(readOnlyMode = enabled) }
        appendLog("INFO", "Read-Only mode set to ${if (enabled) "ON" else "OFF"}")
    }

    fun setFolderJail(enabled: Boolean) {
        _state.update { it.copy(folderJailEnabled = enabled) }
        appendLog("WARN", "Folder Jail set to ${if (enabled) "ON" else "OFF"}")
    }

    fun setSecretGuard(enabled: Boolean) {
        _state.update { it.copy(secretGuardEnabled = enabled) }
        appendLog("INFO", "Secret Guard set to ${if (enabled) "ON" else "OFF"}")
    }

    fun setStandbyTimeoutMinutes(minutes: Int) {
        _state.update { it.copy(standbyTimeoutMinutes = minutes.coerceAtLeast(0)) }
        appendLog("INFO", if (minutes == 0) "Standby auto-pause disabled" else "Standby auto-pause set to ${minutes}m")
    }

    fun setTunnelMode(mode: TunnelMode) {
        _state.update { it.copy(tunnelMode = mode) }
    }

    fun setCloudflareNamedToken(token: String) {
        _state.update { it.copy(cloudflareNamedToken = token) }
    }

    fun setServerRunning(running: Boolean, standbyPaused: Boolean = false) {
        _state.update {
            it.copy(
                serverRunning = running,
                standbyPaused = standbyPaused,
                tunnelStatusText = when {
                    standbyPaused -> "Paused (Standby)"
                    running -> it.tunnelStatusText
                    else -> "Stopped"
                }
            )
        }
    }

    fun updateTunnelStatus(status: String, publicEndpoint: String? = null, authUrl: String? = null) {
        _state.update { cur ->
            cur.copy(
                tunnelStatusText = status,
                publicEndpointUrl = publicEndpoint ?: cur.publicEndpointUrl,
                tunnelAuthUrl = authUrl
            )
        }
    }

    fun updateWorkspaceInfo(pathLabel: String, storageModeLabel: String, bearerToken: String? = null) {
        _state.update { cur ->
            cur.copy(
                activeWorkspacePathLabel = pathLabel,
                storageModeLabel = storageModeLabel,
                workspaceBearerToken = bearerToken ?: cur.workspaceBearerToken
            )
        }
    }

    fun recordToolCall(entry: CallLogEntry) {
        val banner = "${entry.toolName} · ${entry.summary}"
        _state.update { cur ->
            cur.copy(
                recentCalls = (listOf(entry) + cur.recentCalls).take(100),
                latestCallBanner = banner,
                standbyPaused = false
            )
        }
        appendLog(if (entry.isError) "WARN" else "INFO", banner)
    }

    fun markSnapshotReverted(snapshotId: String) {
        _state.update { cur ->
            cur.copy(
                recentCalls = cur.recentCalls.map { call ->
                    if (call.snapshotId == snapshotId) call.copy(reverted = true) else call
                }
            )
        }
        appendLog("INFO", "Reverted snapshot $snapshotId")
    }

    fun setPendingOAuthRequests(requests: List<PendingAuthRequest>) {
        _state.update { it.copy(pendingOAuthRequests = requests) }
    }

    fun appendLog(level: String, message: String) {
        val item = ConsoleLogEntry(System.currentTimeMillis(), level, message)
        _state.update { cur ->
            cur.copy(consoleLogs = (listOf(item) + cur.consoleLogs).take(200))
        }
    }

    companion object {
        val shared: RicogateAppStore = RicogateAppStore()
    }
}
