package com.ricogate.mcp

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.ricogate.mcp.service.McpForegroundService
import com.ricogate.mcp.state.RicogateAppStore
import com.ricogate.mcp.storage.AndroidDirectStorage
import com.ricogate.mcp.storage.KeyStoreVault
import com.ricogate.mcp.storage.SettingsStore
import com.ricogate.mcp.ui.screens.RicogateAppScreen
import com.ricogate.mcp.ui.screens.RicogateScreenCallbacks
import com.ricogate.mcp.ui.theme.RicogateTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    private val store: RicogateAppStore = RicogateAppStore.shared
    private lateinit var settingsStore: SettingsStore
    private lateinit var vault: KeyStoreVault

    private val safTreePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
            }
            lifecycleScope.launch(Dispatchers.IO) {
                settingsStore.setSafWorkspace(uri.toString())
            }
            if (store.state.value.serverRunning) {
                McpForegroundService.sendAction(this, McpForegroundService.ACTION_SET_SAF_TREE) {
                    putExtra(McpForegroundService.EXTRA_TREE_URI, uri.toString())
                }
            } else {
                store.updateWorkspaceInfo(
                    pathLabel = uri.lastPathSegment ?: uri.toString(),
                    storageModeLabel = "SAF (Scoped Tree)"
                )
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        vault = KeyStoreVault(this)

        lifecycleScope.launch(Dispatchers.IO) {
            hydrateStateFromStorage()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            val uiState by store.state.collectAsState()
            val pm = remember { getSystemService(Context.POWER_SERVICE) as PowerManager }
            var ignoringBattery by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(packageName)) }
            var hasDirectGrant by remember { mutableStateOf(AndroidDirectStorage.hasAllFilesAccess()) }

            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
                        hasDirectGrant = AndroidDirectStorage.hasAllFilesAccess()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            RicogateTheme(themeId = uiState.themeId) {
                RicogateAppScreen(
                    state = uiState,
                    isIgnoringBatteryOptimizations = ignoringBattery,
                    hasDirectStorageGrant = hasDirectGrant,
                    callbacks = RicogateScreenCallbacks(
                        onToggleServer = {
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_STOP)
                            } else {
                                McpForegroundService.startService(this)
                            }
                        },
                        onPickSafFolder = { safTreePicker.launch(null) },
                        onOpenAllFilesSettings = { openAllFilesSettingsIfDirect() },
                        onSelectDirectPath = { rawPath -> selectDirectWorkspacePath(rawPath) },
                        onCopyText = { label, text -> copyToClipboard(label, text) },
                        onRotateBearerToken = {
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_ROTATE_TOKEN)
                            } else {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val rotated = vault.rotateWorkspaceToken("default")
                                    val cur = store.state.value
                                    store.updateWorkspaceInfo(cur.activeWorkspacePathLabel, cur.storageModeLabel, rotated)
                                    store.appendLog("INFO", "Rotated workspace bearer token")
                                }
                            }
                        },
                        onSelectTunnelMode = { mode ->
                            store.setTunnelMode(mode)
                            lifecycleScope.launch(Dispatchers.IO) { settingsStore.setTunnelMode(mode) }
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_APPLY_RUNTIME_CONFIG)
                            }
                        },
                        onUpdateCloudflareToken = { token ->
                            store.setCloudflareNamedToken(token)
                            lifecycleScope.launch(Dispatchers.IO) { vault.putCloudflareNamedToken(token) }
                        },
                        onOpenUrl = { url -> openExternalUrl(url) },
                        onUndoSnapshot = { snapId ->
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_UNDO_LAST) {
                                    putExtra(McpForegroundService.EXTRA_SNAPSHOT_ID, snapId)
                                }
                            }
                        },
                        onToggleReadOnly = { enabled ->
                            store.setReadOnly(enabled)
                            lifecycleScope.launch(Dispatchers.IO) { settingsStore.setReadOnlyMode(enabled) }
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_SET_READ_ONLY) {
                                    putExtra(McpForegroundService.EXTRA_READ_ONLY_ENABLED, enabled)
                                }
                            }
                        },
                        onToggleSecretGuard = { enabled ->
                            store.setSecretGuard(enabled)
                            lifecycleScope.launch(Dispatchers.IO) { settingsStore.setSecretGuardEnabled(enabled) }
                        },
                        onApproveOAuth = { reqId ->
                            McpForegroundService.sendAction(this, McpForegroundService.ACTION_OAUTH_APPROVE) {
                                putExtra(McpForegroundService.EXTRA_REQ_ID, reqId)
                            }
                        },
                        onDenyOAuth = { reqId ->
                            McpForegroundService.sendAction(this, McpForegroundService.ACTION_OAUTH_DENY) {
                                putExtra(McpForegroundService.EXTRA_REQ_ID, reqId)
                            }
                        },
                        onRevokeAllOAuth = {
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_REVOKE_OAUTH)
                            }
                        },
                        onOpenBatterySettings = { openBatterySettings() },
                        onSelectTheme = { theme ->
                            store.setTheme(theme)
                            lifecycleScope.launch(Dispatchers.IO) { settingsStore.setThemeId(theme) }
                        },
                        onSelectStandbyMinutes = { mins ->
                            store.setStandbyTimeoutMinutes(mins)
                            lifecycleScope.launch(Dispatchers.IO) { settingsStore.setStandbyTimeoutMinutes(mins) }
                            if (store.state.value.serverRunning) {
                                McpForegroundService.sendAction(this, McpForegroundService.ACTION_APPLY_RUNTIME_CONFIG)
                            }
                        }
                    )
                )
            }
        }
    }

    private suspend fun hydrateStateFromStorage() {
        val prefs = settingsStore.load()
        val token = vault.getOrCreateWorkspaceToken("default")
        val cfToken = vault.getCloudflareNamedToken()

        store.setTheme(prefs.themeId)
        store.setTunnelMode(prefs.tunnelMode)
        if (store.state.value.readOnlyMode != prefs.readOnlyMode) {
            store.setReadOnly(prefs.readOnlyMode)
        }
        if (store.state.value.secretGuardEnabled != prefs.secretGuardEnabled) {
            store.setSecretGuard(prefs.secretGuardEnabled)
        }
        if (store.state.value.standbyTimeoutMinutes != prefs.standbyTimeoutMinutes) {
            store.setStandbyTimeoutMinutes(prefs.standbyTimeoutMinutes)
        }
        if (cfToken.isNotBlank()) {
            store.setCloudflareNamedToken(cfToken)
        }

        when (prefs.workspaceMode) {
            "saf" -> {
                val uriStr = prefs.safTreeUri
                if (!uriStr.isNullOrBlank()) {
                    val uri = Uri.parse(uriStr)
                    val stillPersisted = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
                    if (stillPersisted) {
                        store.updateWorkspaceInfo(
                            pathLabel = uri.lastPathSegment ?: uriStr,
                            storageModeLabel = "SAF (Scoped Tree)",
                            bearerToken = token
                        )
                        return
                    }
                }
            }
            "direct" -> {
                val dirPath = prefs.directPath
                if (!dirPath.isNullOrBlank() && AndroidDirectStorage.isFlavorSupported() && AndroidDirectStorage.hasAllFilesAccess()) {
                    val dir = File(dirPath)
                    if (dir.isDirectory && dir.canRead()) {
                        store.updateWorkspaceInfo(
                            pathLabel = dirPath,
                            storageModeLabel = "Direct FS + JGit",
                            bearerToken = token
                        )
                        return
                    }
                }
            }
        }

        val cur = store.state.value
        store.updateWorkspaceInfo(cur.activeWorkspacePathLabel, cur.storageModeLabel, token)
    }

    private fun selectDirectWorkspacePath(rawPath: String) {
        if (!BuildConfig.ALLOW_DIRECT_STORAGE || !AndroidDirectStorage.hasAllFilesAccess()) {
            openAllFilesSettingsIfDirect()
            return
        }
        val clean = rawPath.trim()
        val dir = File(clean)
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) {
            Toast.makeText(this, "Directory not found or unreadable: $clean", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            settingsStore.setDirectWorkspace(clean)
        }
        if (store.state.value.serverRunning) {
            McpForegroundService.sendAction(this, McpForegroundService.ACTION_SET_DIRECT_PATH) {
                putExtra(McpForegroundService.EXTRA_DIRECT_PATH, clean)
            }
        } else {
            store.updateWorkspaceInfo(clean, "Direct FS + JGit")
            store.appendLog("INFO", "Selected Direct FS workspace: $clean")
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied $label", Toast.LENGTH_SHORT).show()
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Cannot open URL: $url", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Play-compliant battery optimization guide: never requests REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.
     */
    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(appDetails)
        }
    }

    private fun openAllFilesSettingsIfDirect() {
        if (!BuildConfig.ALLOW_DIRECT_STORAGE) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }
}
