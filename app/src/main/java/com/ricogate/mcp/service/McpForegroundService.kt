package com.ricogate.mcp.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.ricogate.mcp.BuildConfig
import com.ricogate.mcp.auth.OAuthManager
import com.ricogate.mcp.security.PathGuard
import com.ricogate.mcp.server.WorkspaceRuntime
import com.ricogate.mcp.server.ricogateMcpModule
import com.ricogate.mcp.state.CallLogEntry
import com.ricogate.mcp.state.RicogateAppStore
import com.ricogate.mcp.storage.AndroidDirectStorage
import com.ricogate.mcp.storage.KeyStoreVault
import com.ricogate.mcp.storage.SafWorkspaceFs
import com.ricogate.mcp.storage.SettingsStore
import com.ricogate.mcp.tools.AndroidToolRegistry
import com.ricogate.mcp.tools.SnapshotStore
import com.ricogate.mcp.tools.ToolCategory
import com.ricogate.mcp.tools.WorkspaceFs
import com.ricogate.mcp.tunnel.CloudflareTunnelProvider
import com.ricogate.mcp.tunnel.TsnetTunnelProvider
import com.ricogate.mcp.tunnel.TunnelRuntimeStatus
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * User-initiated foreground service (`specialUse`) hosting the local Ktor CIO MCP server
 * on 127.0.0.1:2107, OAuth 2.1 consent workflow, Undo SnapshotStore, StandbyWatcher idle
 * auto-pause, and BYO-account tunnel providers (Tailscale tsnet Funnel / Cloudflare).
 */
class McpForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val store: RicogateAppStore = RicogateAppStore.shared
    private lateinit var notifications: NotificationController
    private lateinit var vault: KeyStoreVault
    private lateinit var settingsStore: SettingsStore

    private var server: EmbeddedServer<*, *>? = null
    private var standbyJob: Job? = null
    private var tsnetPollJob: Job? = null
    private var standbyWatcher: StandbyWatcher? = null
    private var snapshotStore: SnapshotStore = SnapshotStore()
    private var oauthManager: OAuthManager? = null
    private var activeSafFs: SafWorkspaceFs? = null
    private var activeDirectPath: Path? = null

    private val tsnetProvider = TsnetTunnelProvider()
    private var cloudflareProvider: CloudflareTunnelProvider? = null

    @Volatile
    private var isRunning: Boolean = false

    @Volatile
    private var isStopped: Boolean = false

    @Volatile
    private var activePublicBaseUrl: String = "http://127.0.0.1:$DEFAULT_PORT"

    override fun onCreate() {
        super.onCreate()
        notifications = NotificationController(this)
        notifications.ensureChannels()
        vault = KeyStoreVault(this)
        settingsStore = SettingsStore(this)
        cloudflareProvider = CloudflareTunnelProvider(
            nativeLibDirPath = applicationInfo.nativeLibraryDir,
            allowBundledCloudflared = BuildConfig.ALLOW_BUNDLED_CLOUDFLARED
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Ensure foreground contract is always satisfied when invoked via startForegroundService on API 26+.
        if (intent?.action != ACTION_STOP) {
            startForegroundWithSpec()
        }
        when (intent?.action) {
            ACTION_STOP -> {
                scope.launch { stopAllAndFinish("Stopped by user") }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_READ_ONLY -> {
                val next = !store.state.value.readOnlyMode
                store.setReadOnly(next)
                scope.launch { settingsStore.setReadOnlyMode(next) }
                refreshPersistentNotification()
                return START_STICKY
            }

            ACTION_SET_READ_ONLY -> {
                val enabled = intent.getBooleanExtra(EXTRA_READ_ONLY_ENABLED, store.state.value.readOnlyMode)
                if (store.state.value.readOnlyMode != enabled) {
                    store.setReadOnly(enabled)
                }
                scope.launch { settingsStore.setReadOnlyMode(enabled) }
                refreshPersistentNotification()
                return START_STICKY
            }

            ACTION_APPLY_RUNTIME_CONFIG -> {
                scope.launch {
                    lifecycleMutex.withLock {
                        if (isRunning) {
                            startStandbyLoop()
                            stopTunnels()
                            startConfiguredTunnel()
                            refreshPersistentNotification()
                        }
                    }
                }
                return START_STICKY
            }

            ACTION_UNDO_LAST -> {
                scope.launch { performUndo(intent.getStringExtra(EXTRA_SNAPSHOT_ID)) }
                return START_STICKY
            }

            ACTION_OAUTH_APPROVE -> {
                val reqId = intent.getStringExtra(EXTRA_REQ_ID)
                if (!reqId.isNullOrBlank()) handleOAuthDecision(reqId, approve = true)
                return START_STICKY
            }

            ACTION_OAUTH_DENY -> {
                val reqId = intent.getStringExtra(EXTRA_REQ_ID)
                if (!reqId.isNullOrBlank()) handleOAuthDecision(reqId, approve = false)
                return START_STICKY
            }

            ACTION_REVOKE_OAUTH -> {
                val count = oauthManager?.revokeWorkspace("default") ?: 0
                store.setPendingOAuthRequests(emptyList())
                store.appendLog("WARN", "Revoked $count active OAuth token(s)/request(s)")
                return START_STICKY
            }

            ACTION_ROTATE_TOKEN -> {
                scope.launch {
                    lifecycleMutex.withLock {
                        val newToken = vault.rotateWorkspaceToken("default")
                        val cur = store.state.value
                        store.updateWorkspaceInfo(cur.activeWorkspacePathLabel, cur.storageModeLabel, newToken)
                        store.appendLog("INFO", "Rotated workspace bearer token — restarting Ktor server")
                        if (server != null) restartMcpServerLocked()
                    }
                }
                return START_STICKY
            }

            ACTION_SET_SAF_TREE -> {
                val uriStr = intent.getStringExtra(EXTRA_TREE_URI)
                if (!uriStr.isNullOrBlank()) {
                    scope.launch {
                        lifecycleMutex.withLock {
                            settingsStore.setSafWorkspace(uriStr)
                            attachSafWorkspace(Uri.parse(uriStr))
                            if (server != null) restartMcpServerLocked()
                        }
                    }
                }
                return START_STICKY
            }

            ACTION_SET_DIRECT_PATH -> {
                val dirPath = intent.getStringExtra(EXTRA_DIRECT_PATH)
                if (!dirPath.isNullOrBlank() && AndroidDirectStorage.isFlavorSupported() && AndroidDirectStorage.hasAllFilesAccess()) {
                    scope.launch {
                        lifecycleMutex.withLock {
                            val path = Path.of(dirPath)
                            if (Files.isDirectory(path) && Files.isReadable(path)) {
                                activeSafFs = null
                                activeDirectPath = path
                                settingsStore.setDirectWorkspace(dirPath)
                                store.updateWorkspaceInfo(path.toString(), "Direct FS + JGit")
                                store.appendLog("INFO", "Mounted Direct FS workspace: $path")
                                if (server != null) restartMcpServerLocked()
                            } else {
                                store.appendLog("WARN", "Direct FS path does not exist or is not readable: $dirPath")
                            }
                        }
                    }
                }
                return START_STICKY
            }

            ACTION_START, null -> {
                scope.launch {
                    startMcpAndTunnel()
                }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    /**
     * Defensive Android 14/15 foreground-service timeout handler.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        store.appendLog("WARN", "OS foreground service timeout received — pausing cleanly")
        scope.launch { stopAllAndFinish("Paused on OS timeout") }
    }

    private fun startForegroundWithSpec() {
        val st = store.state.value
        val notif = notifications.buildServiceNotification(
            workspaceName = st.activeWorkspaceName,
            tunnelStatus = st.tunnelStatusText,
            latestCallBanner = st.latestCallBanner,
            readOnlyMode = st.readOnlyMode
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationController.NOTIF_SERVICE_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NotificationController.NOTIF_SERVICE_ID, notif)
        }
    }

    private suspend fun hydratePersistedWorkspaceIfNeeded() {
        val prefs = settingsStore.load()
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
        val cfToken = vault.getCloudflareNamedToken()
        if (cfToken.isNotBlank()) {
            store.setCloudflareNamedToken(cfToken)
        }

        if (activeSafFs == null && activeDirectPath == null) {
            when (prefs.workspaceMode) {
                "saf" -> {
                    val uriStr = prefs.safTreeUri
                    if (!uriStr.isNullOrBlank()) {
                        val parsed = Uri.parse(uriStr)
                        val stillPersisted = contentResolver.persistedUriPermissions.any { it.uri == parsed && it.isReadPermission }
                        if (stillPersisted) {
                            attachSafWorkspace(parsed)
                        }
                    }
                }
                "direct" -> {
                    val dirPath = prefs.directPath
                    if (!dirPath.isNullOrBlank() && AndroidDirectStorage.isFlavorSupported() && AndroidDirectStorage.hasAllFilesAccess()) {
                        val path = Path.of(dirPath)
                        if (Files.isDirectory(path) && Files.isReadable(path)) {
                            activeDirectPath = path
                            store.updateWorkspaceInfo(path.toString(), "Direct FS + JGit")
                        }
                    }
                }
            }
        }
    }

    private suspend fun attachSafWorkspace(treeUri: Uri) {
        val sandboxDir = SafWorkspaceFs.defaultSandboxDir(this)
        val safFs = SafWorkspaceFs(
            context = this,
            treeUri = treeUri,
            primaryRoot = sandboxDir,
            onSyncError = { warn -> store.appendLog("WARN", warn) }
        )
        val synced = try {
            safFs.reindexAndSyncToCache()
        } catch (e: Exception) {
            store.appendLog("WARN", "SAF sync warning: ${e.message}")
            0
        }
        activeDirectPath = null
        activeSafFs = safFs
        store.updateWorkspaceInfo(
            pathLabel = treeUri.lastPathSegment ?: treeUri.toString(),
            storageModeLabel = "SAF (Scoped Tree · $synced files)"
        )
        store.appendLog("INFO", "Indexed SAF tree ($synced files cached in app sandbox)")
    }

    private suspend fun startMcpAndTunnel() {
        lifecycleMutex.withLock {
            if (isRunning && server != null) {
                refreshPersistentNotification()
                return
            }
            isStopped = false
            hydratePersistedWorkspaceIfNeeded()
            restartMcpServerLocked()
            startConfiguredTunnel()
            startStandbyLoop()
            isRunning = true
            store.setServerRunning(running = true, standbyPaused = false)
            RicogateTileService.requestSync(this)
            refreshPersistentNotification()
        }
    }

    private suspend fun restartMcpServerLocked() {
        try {
            server?.stop(gracePeriodMillis = 250, timeoutMillis = 1000)
        } catch (_: Exception) {
        }
        server = null

        val token = vault.getOrCreateWorkspaceToken("default")
        val st = store.state.value
        val workspaceFs: WorkspaceFs = resolveActiveWorkspaceFs()
        val pathGuard = PathGuard(
            primaryRoot = workspaceFs.primaryRoot,
            protectSecrets = st.secretGuardEnabled,
            workspaceReadOnly = false,
            protectSecretsProvider = { store.state.value.secretGuardEnabled }
        )
        val registry = AndroidToolRegistry(
            pathGuard = pathGuard,
            workspaceFs = workspaceFs,
            snapshotStore = snapshotStore,
            readOnlyProvider = { store.state.value.readOnlyMode },
            secretsProvider = {
                listOfNotNull(
                    store.state.value.workspaceBearerToken.takeIf { it.isNotBlank() },
                    store.state.value.cloudflareNamedToken.takeIf { it.isNotBlank() }
                )
            }
        )

        val runtime = WorkspaceRuntime(
            id = "default",
            name = st.activeWorkspaceName,
            bearerToken = token,
            readOnly = st.readOnlyMode,
            toolRegistry = registry,
            readOnlyProvider = { store.state.value.readOnlyMode }
        )
        val workspaces = mapOf("default" to runtime)

        val manager = OAuthManager(
            version = BuildConfig.VERSION_NAME,
            workspaceExists = { workspaces.containsKey(it) },
            workspaceNameOf = { workspaces[it]?.name ?: it },
            onPendingRequestCreated = { req ->
                val clientName = oauthManager?.getClient(req.clientId)?.clientName ?: req.clientId
                store.setPendingOAuthRequests(oauthManager?.listPendingRequests().orEmpty())
                notifications.showOAuthConsentNotification(req, clientName, runtime.name)
                store.appendLog("INFO", "OAuth consent pending: $clientName (code ${req.verifyCode})")
            },
            onStateChanged = {
                val mgr = oauthManager
                if (mgr != null) {
                    scope.launch {
                        runCatching { vault.putOAuthState(mgr.serializeState()) }
                    }
                }
            }
        )
        runCatching {
            val savedState = vault.getOAuthState()
            if (!savedState.isNullOrBlank()) {
                manager.restoreState(savedState)
            }
        }
        oauthManager = manager

        store.updateWorkspaceInfo(
            pathLabel = st.activeWorkspacePathLabel,
            storageModeLabel = if (workspaceFs.supportsNativeGit) "Direct FS + JGit" else st.storageModeLabel,
            bearerToken = token
        )

        val engine = embeddedServer(CIO, host = "127.0.0.1", port = DEFAULT_PORT) {
            ricogateMcpModule(
                workspaces = workspaces,
                oauthManager = manager,
                publicBaseUrlProvider = { activePublicBaseUrl },
                themeProvider = { store.state.value.themeId },
                onToolCallDetailed = { _, toolName, summary, isError, snapshotId, oldSnippet, newSnippet ->
                    standbyWatcher?.markActive()
                    val cat = inferCategory(toolName)
                    val entry = CallLogEntry(
                        id = "call_${UUID.randomUUID().toString().take(8)}",
                        timestampMs = System.currentTimeMillis(),
                        toolName = toolName,
                        category = cat,
                        summary = summary.ifBlank { "completed" },
                        isError = isError,
                        snapshotId = snapshotId,
                        oldSnippet = oldSnippet,
                        newSnippet = newSnippet
                    )
                    store.recordToolCall(entry)
                    refreshPersistentNotification()
                }
            )
        }
        engine.start(wait = false)
        server = engine
        store.appendLog("INFO", "Ktor CIO MCP server listening on http://127.0.0.1:$DEFAULT_PORT/w/ws_default/mcp")
    }

    private fun resolveActiveWorkspaceFs(): WorkspaceFs {
        activeSafFs?.let { return it }
        activeDirectPath?.let { dir ->
            if (AndroidDirectStorage.isFlavorSupported() && AndroidDirectStorage.hasAllFilesAccess()) {
                return AndroidDirectStorage.openDirectWorkspace(dir)
            }
        }
        val st = store.state.value
        if (AndroidDirectStorage.isFlavorSupported() &&
            AndroidDirectStorage.hasAllFilesAccess() &&
            st.storageModeLabel.startsWith("Direct")
        ) {
            return AndroidDirectStorage.openDirectWorkspace(Path.of(st.activeWorkspacePathLabel))
        }
        val sandbox = SafWorkspaceFs.defaultSandboxDir(this)
        return object : WorkspaceFs {
            override val supportsNativeGit: Boolean = false
            override val primaryRoot: Path = sandbox
        }
    }

    private fun stopTunnels() {
        tsnetPollJob?.cancel()
        tsnetPollJob = null
        try {
            tsnetProvider.stop()
            cloudflareProvider?.stop()
        } catch (_: Exception) {
        }
    }

    private fun startConfiguredTunnel() {
        tsnetPollJob?.cancel()
        tsnetPollJob = null
        val st = store.state.value
        val stateDir = filesDir.resolve("tunnel-state").apply { mkdirs() }.absolutePath
        when (st.tunnelMode) {
            TunnelMode.TSNET_FUNNEL -> {
                val info = tsnetProvider.start(
                    mode = TunnelMode.TSNET_FUNNEL,
                    localPort = DEFAULT_PORT,
                    stateDirPath = stateDir,
                    userTokenOrAuth = null
                )
                handleTunnelSessionInfo(info.status, info.publicUrl, info.loginUrl, info.message)
                if (info.status == TunnelRuntimeStatus.AWAITING_LOGIN) {
                    startTsnetPollingLoop()
                }
            }

            TunnelMode.CLOUDFLARE_NAMED, TunnelMode.CLOUDFLARE_QUICK_DEV -> {
                val cf = cloudflareProvider ?: return
                val token = if (st.tunnelMode == TunnelMode.CLOUDFLARE_NAMED) st.cloudflareNamedToken else null
                val info = try {
                    cf.start(st.tunnelMode, DEFAULT_PORT, stateDir, token)
                } catch (e: Exception) {
                    store.updateTunnelStatus("Config error: ${e.message}")
                    store.appendLog("WARN", "Tunnel config error: ${e.message}")
                    return
                }
                handleTunnelSessionInfo(info.status, info.publicUrl, info.loginUrl, info.message)
            }
        }
    }

    private fun startTsnetPollingLoop() {
        tsnetPollJob?.cancel()
        tsnetPollJob = scope.launch {
            while (isActive && !isStopped) {
                delay(2_000L)
                val info = tsnetProvider.pollStatus()
                when (info.status) {
                    TunnelRuntimeStatus.RUNNING -> {
                        handleTunnelSessionInfo(info.status, info.publicUrl, info.loginUrl, info.message)
                        RicogateTileService.requestSync(this@McpForegroundService)
                        refreshPersistentNotification()
                        break
                    }
                    TunnelRuntimeStatus.UNAVAILABLE -> {
                        handleTunnelSessionInfo(info.status, info.publicUrl, info.loginUrl, info.message)
                        refreshPersistentNotification()
                        break
                    }
                    TunnelRuntimeStatus.AWAITING_LOGIN -> {
                        if (!info.loginUrl.isNullOrBlank() && store.state.value.tunnelAuthUrl != info.loginUrl) {
                            handleTunnelSessionInfo(info.status, info.publicUrl, info.loginUrl, info.message)
                        }
                    }
                    else -> break
                }
            }
        }
    }

    private fun handleTunnelSessionInfo(
        status: TunnelRuntimeStatus,
        publicUrl: String?,
        loginUrl: String?,
        message: String
    ) {
        if (!publicUrl.isNullOrBlank()) {
            activePublicBaseUrl = publicUrl.trimEnd('/')
            store.updateTunnelStatus(
                status = "Tunnel Live",
                publicEndpoint = "$activePublicBaseUrl/w/ws_default/mcp",
                authUrl = null
            )
        } else {
            activePublicBaseUrl = "http://127.0.0.1:$DEFAULT_PORT"
            val label = when (status) {
                TunnelRuntimeStatus.AWAITING_LOGIN -> "Awaiting Tailscale Sign-In"
                TunnelRuntimeStatus.NATIVE_LIB_NOT_BUNDLED -> "Local Only (libtsnet_tunnel.so not bundled)"
                TunnelRuntimeStatus.AAR_NOT_BUNDLED -> "Local Only (tsnet AAR not bundled)"
                TunnelRuntimeStatus.RATE_LIMITED -> "Rate-Limited (Retry-After)"
                else -> "Local Only (127.0.0.1:$DEFAULT_PORT)"
            }
            store.updateTunnelStatus(
                status = label,
                publicEndpoint = "$activePublicBaseUrl/w/ws_default/mcp",
                authUrl = loginUrl
            )
        }
        store.appendLog("INFO", message)
    }

    private fun startStandbyLoop() {
        standbyJob?.cancel()
        val mins = store.state.value.standbyTimeoutMinutes
        if (mins <= 0) {
            standbyWatcher = null
            return
        }
        val watcher = StandbyWatcher(
            idleTimeoutMs = mins * 60_000L,
            onAutoPause = {
                store.appendLog("INFO", "Idle for ${mins}m — auto-pausing tunnel and MCP server")
                scope.launch { stopAllAndFinish("Paused (Standby)", standby = true) }
            }
        )
        watcher.markActive()
        standbyWatcher = watcher
        standbyJob = scope.launch {
            while (isActive) {
                delay(30_000L)
                if (watcher.evaluateIdle()) break
            }
        }
    }

    private fun handleOAuthDecision(reqId: String, approve: Boolean) {
        val manager = oauthManager ?: return
        try {
            manager.decidePendingRequest(reqId, approve)
            notifications.cancelOAuthNotification(reqId)
            store.setPendingOAuthRequests(manager.listPendingRequests())
            store.appendLog("INFO", "OAuth request $reqId ${if (approve) "APPROVED" else "DENIED"}")
        } catch (e: Exception) {
            store.appendLog("WARN", "OAuth decision failed: ${e.message}")
        }
    }

    private fun performUndo(explicitSnapshotId: String?) {
        val targetId = explicitSnapshotId ?: snapshotStore.latestUnreverted()?.id
        if (targetId == null) {
            store.appendLog("WARN", "No Undo snapshot available")
            return
        }
        try {
            val res = snapshotStore.revert(targetId, checkConflicts = true)
            activeSafFs?.onFilesMutated(
                mutatedRelPaths = res.writtenPaths,
                deletedRelPaths = res.deletedPaths
            )
            store.markSnapshotReverted(res.snapshotId)
            refreshPersistentNotification()
        } catch (e: Exception) {
            store.appendLog("WARN", "Undo failed: ${e.message}")
        }
    }

    private fun refreshPersistentNotification() {
        val st = store.state.value
        notifications.updateServiceNotification(
            workspaceName = st.activeWorkspaceName,
            tunnelStatus = st.tunnelStatusText,
            latestCallBanner = st.latestCallBanner,
            readOnlyMode = st.readOnlyMode
        )
    }

    private suspend fun stopAllAndFinish(reason: String, standby: Boolean = false) {
        lifecycleMutex.withLock {
            if (isStopped) return
            isStopped = true
            isRunning = false
            standbyJob?.cancel()
            standbyJob = null
            stopTunnels()
            try {
                server?.stop(gracePeriodMillis = 200, timeoutMillis = 800)
            } catch (_: Exception) {
            }
            server = null
            store.setServerRunning(running = false, standbyPaused = standby)
            store.appendLog("INFO", reason)
            RicogateTileService.requestSync(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (!isStopped) {
            runBlocking(Dispatchers.IO) {
                stopAllAndFinish("Service destroyed")
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun inferCategory(toolName: String): ToolCategory = when (toolName) {
        "write_files", "edit_files", "delete_file", "move_file" -> ToolCategory.FILE_WRITE
        "git" -> ToolCategory.GIT
        "fetch_url" -> ToolCategory.WEB
        "batch", "batch_read" -> ToolCategory.WORKFLOW
        else -> ToolCategory.FILE_READ
    }

    companion object {
        const val DEFAULT_PORT = 2107

        const val ACTION_START = "com.ricogate.mcp.action.START"
        const val ACTION_STOP = "com.ricogate.mcp.action.STOP"
        const val ACTION_TOGGLE_READ_ONLY = "com.ricogate.mcp.action.TOGGLE_READ_ONLY"
        const val ACTION_SET_READ_ONLY = "com.ricogate.mcp.action.SET_READ_ONLY"
        const val ACTION_APPLY_RUNTIME_CONFIG = "com.ricogate.mcp.action.APPLY_RUNTIME_CONFIG"
        const val ACTION_UNDO_LAST = "com.ricogate.mcp.action.UNDO_LAST"
        const val ACTION_OAUTH_APPROVE = "com.ricogate.mcp.action.OAUTH_APPROVE"
        const val ACTION_OAUTH_DENY = "com.ricogate.mcp.action.OAUTH_DENY"
        const val ACTION_REVOKE_OAUTH = "com.ricogate.mcp.action.REVOKE_OAUTH"
        const val ACTION_ROTATE_TOKEN = "com.ricogate.mcp.action.ROTATE_TOKEN"
        const val ACTION_SET_SAF_TREE = "com.ricogate.mcp.action.SET_SAF_TREE"
        const val ACTION_SET_DIRECT_PATH = "com.ricogate.mcp.action.SET_DIRECT_PATH"

        const val EXTRA_REQ_ID = "extra_req_id"
        const val EXTRA_SNAPSHOT_ID = "extra_snapshot_id"
        const val EXTRA_TREE_URI = "extra_tree_uri"
        const val EXTRA_DIRECT_PATH = "extra_direct_path"
        const val EXTRA_READ_ONLY_ENABLED = "extra_read_only_enabled"

        fun startService(context: Context) {
            val intent = Intent(context, McpForegroundService::class.java).apply { action = ACTION_START }
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendAction(context: Context, action: String, extras: (Intent.() -> Unit)? = null) {
            val intent = Intent(context, McpForegroundService::class.java).apply {
                this.action = action
                extras?.invoke(this)
            }
            if (action == ACTION_START || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
