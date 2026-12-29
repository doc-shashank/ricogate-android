package com.ricogate.mcp.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ricogate.mcp.BuildConfig
import com.ricogate.mcp.service.TunnelMode
import com.ricogate.mcp.service.TunnelPolicy
import com.ricogate.mcp.state.CallLogEntry
import com.ricogate.mcp.state.RicogateUiState
import com.ricogate.mcp.state.WordDiffEngine
import com.ricogate.mcp.state.WordSpanKind
import com.ricogate.mcp.theme.OAuthConsentHtml
import com.ricogate.mcp.theme.RicogateThemeId
import com.ricogate.mcp.tools.ToolCategory
import com.ricogate.mcp.ui.theme.LocalRicogatePalette
import com.ricogate.mcp.ui.theme.RicogateFonts
import com.ricogate.mcp.ui.theme.RicogatePalette
import com.ricogate.mcp.ui.theme.ricogateCardTopSheen
import com.ricogate.mcp.ui.theme.ricogateRadialGlow

data class RicogateScreenCallbacks(
    val onToggleServer: () -> Unit,
    val onPickSafFolder: () -> Unit,
    val onOpenAllFilesSettings: () -> Unit,
    val onSelectDirectPath: (String) -> Unit = {},
    val onCopyText: (label: String, text: String) -> Unit,
    val onRotateBearerToken: () -> Unit,
    val onSelectTunnelMode: (TunnelMode) -> Unit,
    val onUpdateCloudflareToken: (String) -> Unit,
    val onOpenUrl: (String) -> Unit,
    val onUndoSnapshot: (String) -> Unit,
    val onToggleReadOnly: (Boolean) -> Unit,
    val onToggleSecretGuard: (Boolean) -> Unit,
    val onApproveOAuth: (String) -> Unit,
    val onDenyOAuth: (String) -> Unit,
    val onRevokeAllOAuth: () -> Unit,
    val onOpenBatterySettings: () -> Unit,
    val onSelectTheme: (RicogateThemeId) -> Unit,
    val onSelectStandbyMinutes: (Int) -> Unit
)

@Composable
fun RicogateAppScreen(
    state: RicogateUiState,
    isIgnoringBatteryOptimizations: Boolean,
    hasDirectStorageGrant: Boolean,
    callbacks: RicogateScreenCallbacks
) {
    val palette = LocalRicogatePalette.current
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Workspace", "Calls", "Security", "Console")

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            BrandHeader(
                state = state,
                palette = palette,
                onToggleServer = callbacks.onToggleServer
            )
        },
        bottomBar = {
            NavigationBar(
                containerColor = palette.card,
                tonalElevation = 0.dp
            ) {
                tabs.forEachIndexed { idx, label ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = {
                            val badge = when (idx) {
                                0 -> "WS"
                                1 -> "${state.recentCalls.size}"
                                2 -> if (state.pendingOAuthRequests.isNotEmpty()) "${state.pendingOAuthRequests.size}!" else "OK"
                                else -> ">_"
                            }
                            Text(
                                text = badge,
                                fontFamily = RicogateFonts.CodeMono,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        },
                        label = { Text(label, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = palette.gold,
                            selectedTextColor = palette.gold,
                            unselectedIconColor = palette.muted,
                            unselectedTextColor = palette.muted,
                            indicatorColor = palette.gold.copy(alpha = 0.14f)
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .ricogateRadialGlow(palette)
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> WorkspaceTab(
                    state = state,
                    hasDirectStorageGrant = hasDirectStorageGrant,
                    callbacks = callbacks
                )
                1 -> CallsTab(state = state, callbacks = callbacks)
                2 -> SecurityTab(
                    state = state,
                    isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
                    callbacks = callbacks
                )
                else -> ConsoleTab(state = state, callbacks = callbacks)
            }
        }
    }
}

@Composable
private fun BrandHeader(
    state: RicogateUiState,
    palette: RicogatePalette,
    onToggleServer: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.bg.copy(alpha = 0.94f))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "RICOGATE",
                    style = TextStyle(
                        brush = palette.wordmarkBrush,
                        fontFamily = RicogateFonts.BrandDisplay,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                        letterSpacing = 3.sp
                    )
                )
                Spacer(modifier = Modifier.height(3.dp))
                Box(
                    modifier = Modifier
                        .width(120.dp)
                        .height(1.5.dp)
                        .background(palette.brandRuleBrush)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDotPill(
                    label = when {
                        state.serverRunning -> "LIVE"
                        state.standbyPaused -> "PAUSED"
                        else -> "OFF"
                    },
                    dotColor = when {
                        state.serverRunning -> palette.ok
                        state.standbyPaused -> palette.gold
                        else -> palette.muted
                    },
                    palette = palette
                )
                GradientActionButton(
                    text = if (state.serverRunning) "Stop" else "Start",
                    palette = palette,
                    onClick = onToggleServer
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "${state.tunnelStatusText} · ${state.latestCallBanner}",
            color = palette.muted,
            fontSize = 11.sp,
            fontFamily = RicogateFonts.CodeMono,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun WorkspaceTab(
    state: RicogateUiState,
    hasDirectStorageGrant: Boolean,
    callbacks: RicogateScreenCallbacks
) {
    val palette = LocalRicogatePalette.current
    var showDirectPicker by remember { mutableStateOf(false) }
    var directPathDraft by remember(state.activeWorkspacePathLabel) {
        mutableStateOf(
            if (state.activeWorkspacePathLabel.startsWith("/")) state.activeWorkspacePathLabel
            else "/storage/emulated/0/Documents"
        )
    }

    if (showDirectPicker) {
        AlertDialog(
            onDismissRequest = { showDirectPicker = false },
            containerColor = palette.card,
            title = { Text("Select Direct FS Folder", color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Choose a quick path or enter any readable folder on shared storage:",
                        color = palette.muted,
                        fontSize = 12.sp
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "Documents" to "/storage/emulated/0/Documents",
                            "Download" to "/storage/emulated/0/Download",
                            "Internal" to "/storage/emulated/0"
                        ).forEach { (label, path) ->
                            OutlinedButton(
                                onClick = { directPathDraft = path },
                                shape = RoundedCornerShape(palette.radiusSm),
                                border = BorderStroke(1.dp, palette.border)
                            ) {
                                Text(label, color = palette.gold, fontSize = 11.sp)
                            }
                        }
                    }
                    OutlinedTextField(
                        value = directPathDraft,
                        onValueChange = { directPathDraft = it },
                        singleLine = true,
                        label = { Text("Folder path", fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showDirectPicker = false
                    callbacks.onSelectDirectPath(directPathDraft)
                }) {
                    Text("Mount", color = palette.gold, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDirectPicker = false }) {
                    Text("Cancel", color = palette.muted)
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            RicogateCard(title = "Active Workspace", subtitle = state.storageModeLabel) {
                Text(
                    text = state.activeWorkspacePathLabel,
                    color = palette.text,
                    fontFamily = RicogateFonts.CodeMono,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GradientActionButton(
                        text = "Pick SAF Folder",
                        palette = palette,
                        onClick = callbacks.onPickSafFolder
                    )
                    if (BuildConfig.ALLOW_DIRECT_STORAGE) {
                        OutlinedButton(
                            onClick = {
                                if (hasDirectStorageGrant) {
                                    showDirectPicker = true
                                } else {
                                    callbacks.onOpenAllFilesSettings()
                                }
                            },
                            shape = RoundedCornerShape(palette.radiusSm),
                            border = BorderStroke(1.dp, palette.border)
                        ) {
                            Text(
                                text = if (hasDirectStorageGrant) "Pick Direct FS" else "Enable Direct FS",
                                color = palette.gold,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }

        item {
            RicogateCard(title = "Gemini @ Connector Endpoint", subtitle = "Streamable HTTP + OAuth 2.1") {
                Text(
                    text = state.publicEndpointUrl,
                    color = palette.gold,
                    fontFamily = RicogateFonts.CodeMono,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { callbacks.onCopyText("MCP Endpoint URL", state.publicEndpointUrl) },
                        shape = RoundedCornerShape(palette.radiusSm),
                        border = BorderStroke(1.dp, palette.border)
                    ) {
                        Text("Copy URL", color = palette.text, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { callbacks.onCopyText("Workspace Token", state.workspaceBearerToken) },
                        shape = RoundedCornerShape(palette.radiusSm),
                        border = BorderStroke(1.dp, palette.border),
                        enabled = state.workspaceBearerToken.isNotBlank()
                    ) {
                        Text("Copy Token", color = palette.text, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = callbacks.onRotateBearerToken,
                        shape = RoundedCornerShape(palette.radiusSm),
                        border = BorderStroke(1.dp, palette.border)
                    ) {
                        Text("Rotate", color = palette.muted, fontSize = 12.sp)
                    }
                }
            }
        }

        item {
            RicogateCard(title = "HTTPS Tunnel (BYO Account)", subtitle = "Zero runtime binary downloads") {
                TunnelMode.entries.forEach { mode ->
                    val desc = TunnelPolicy.describe(mode)
                    val selected = state.tunnelMode == mode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(palette.radiusSm))
                            .border(
                                width = 1.dp,
                                color = if (selected) palette.gold else palette.border,
                                shape = RoundedCornerShape(palette.radiusSm)
                            )
                            .background(if (selected) palette.gold.copy(alpha = 0.08f) else Color.Transparent)
                            .clickable { callbacks.onSelectTunnelMode(mode) }
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(desc.label, color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            val note = when {
                                desc.isDevOnly -> "Dev / Testing Only · SSE unsupported · strict 429/1015 backoff"
                                mode == TunnelMode.TSNET_FUNNEL -> "Recommended · Personal plan non-commercial · Port 443"
                                else -> "Bring your own Cloudflare tunnel token · Port 443"
                            }
                            Text(note, color = if (desc.isDevOnly) palette.err else palette.muted, fontSize = 11.sp)
                        }
                        if (selected) {
                            Text("ACTIVE", color = palette.gold, fontFamily = RicogateFonts.CodeMono, fontSize = 10.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                if (state.tunnelMode == TunnelMode.CLOUDFLARE_NAMED) {
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedTextField(
                        value = state.cloudflareNamedToken,
                        onValueChange = callbacks.onUpdateCloudflareToken,
                        label = { Text("Cloudflare Named Tunnel Token (BYO)", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                val loginUrl = state.tunnelAuthUrl
                if (!loginUrl.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    GradientActionButton(
                        text = "Sign in to Tailscale (BYO)",
                        palette = palette,
                        onClick = { callbacks.onOpenUrl(loginUrl) }
                    )
                }
            }
        }
    }
}

@Composable
private fun CallsTab(
    state: RicogateUiState,
    callbacks: RicogateScreenCallbacks
) {
    val palette = LocalRicogatePalette.current
    if (state.recentCalls.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                text = "No MCP tool calls yet.\nConnect Gemini Android @ connector or Gemini Web to begin.",
                color = palette.muted,
                fontSize = 13.sp
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(state.recentCalls, key = { it.id }) { call ->
            CallItemCard(call = call, palette = palette, onUndo = callbacks.onUndoSnapshot)
        }
    }
}

@Composable
private fun CallItemCard(
    call: CallLogEntry,
    palette: RicogatePalette,
    onUndo: (String) -> Unit
) {
    val accent = when (call.category) {
        ToolCategory.FILE_READ -> palette.icoRead
        ToolCategory.FILE_WRITE -> palette.icoWrite
        ToolCategory.GIT -> palette.icoGit
        ToolCategory.WORKFLOW -> palette.icoWorkflow
        ToolCategory.WEB -> palette.text
    }
    Surface(
        color = palette.card,
        shape = RoundedCornerShape(palette.radius),
        border = BorderStroke(1.dp, if (call.isError) palette.err.copy(alpha = 0.6f) else palette.border),
        modifier = Modifier
            .fillMaxWidth()
            .ricogateCardTopSheen(palette)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = call.toolName,
                    color = accent,
                    fontFamily = RicogateFonts.CodeMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                if (call.snapshotId != null) {
                    if (call.reverted) {
                        Text("REVERTED", color = palette.muted, fontFamily = RicogateFonts.CodeMono, fontSize = 10.sp)
                    } else {
                        OutlinedButton(
                            onClick = { onUndo(call.snapshotId) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            shape = RoundedCornerShape(palette.radiusSm),
                            border = BorderStroke(1.dp, palette.gold.copy(alpha = 0.6f))
                        ) {
                            Text("1-Tap Undo", color = palette.gold, fontSize = 11.sp)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = call.summary,
                color = if (call.isError) palette.err else palette.text,
                fontFamily = RicogateFonts.CodeMono,
                fontSize = 12.sp
            )
            if (call.oldSnippet != null && call.newSnippet != null) {
                Spacer(modifier = Modifier.height(8.dp))
                val spans = remember(call.oldSnippet, call.newSnippet) {
                    WordDiffEngine.diffLines(call.oldSnippet, call.newSnippet)
                }
                val annotated = buildAnnotatedString {
                    for (span in spans) {
                        when (span.kind) {
                            WordSpanKind.EQUAL -> append(span.text)
                            WordSpanKind.REMOVED -> withStyle(
                                SpanStyle(background = palette.err.copy(alpha = 0.28f), color = palette.text)
                            ) { append(span.text) }
                            WordSpanKind.ADDED -> withStyle(
                                SpanStyle(background = palette.ok.copy(alpha = 0.28f), color = palette.text)
                            ) { append(span.text) }
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(palette.radiusSm))
                        .background(palette.cardElevated)
                        .padding(8.dp)
                ) {
                    Text(
                        text = annotated,
                        fontFamily = RicogateFonts.CodeMono,
                        fontSize = 11.sp,
                        color = palette.text
                    )
                }
            }
        }
    }
}

@Composable
private fun SecurityTab(
    state: RicogateUiState,
    isIgnoringBatteryOptimizations: Boolean,
    callbacks: RicogateScreenCallbacks
) {
    val palette = LocalRicogatePalette.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.pendingOAuthRequests.isNotEmpty()) {
            item {
                RicogateCard(title = "Pending OAuth 2.1 Approvals", subtitle = "Verify 6-character code") {
                    state.pendingOAuthRequests.forEach { req ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(palette.radiusSm))
                                .background(palette.cardElevated)
                                .border(1.dp, palette.gold.copy(alpha = 0.5f), RoundedCornerShape(palette.radiusSm))
                                .padding(10.dp)
                        ) {
                            Text(
                                text = "Code: ${req.verifyCode}",
                                color = palette.gold,
                                fontFamily = RicogateFonts.CodeMono,
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp
                            )
                            Text("Client: ${req.clientId} · Scope: ${req.scope}", color = palette.muted, fontSize = 12.sp)
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GradientActionButton(
                                    text = "Approve",
                                    palette = palette,
                                    onClick = { callbacks.onApproveOAuth(req.reqId) }
                                )
                                OutlinedButton(
                                    onClick = { callbacks.onDenyOAuth(req.reqId) },
                                    shape = RoundedCornerShape(palette.radiusSm),
                                    border = BorderStroke(1.dp, palette.err)
                                ) {
                                    Text("Deny", color = palette.err, fontSize = 12.sp)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }
        }

        item {
            RicogateCard(title = "Fail-Closed Guardrails", subtitle = "Zero arbitrary shell execution") {
                SecurityToggleRow(
                    title = "Read-Only Mode",
                    subtitle = "Hide write_files, edit_files, delete_file, move_file, batch",
                    checked = state.readOnlyMode,
                    onCheckedChange = callbacks.onToggleReadOnly,
                    palette = palette
                )
                HorizontalDivider(color = palette.border, modifier = Modifier.padding(vertical = 8.dp))
                SecurityToggleRow(
                    title = "Secret Guard",
                    subtitle = "Block .env*, private keys, .ssh/*, .aws/credentials",
                    checked = state.secretGuardEnabled,
                    onCheckedChange = callbacks.onToggleSecretGuard,
                    palette = palette
                )
                HorizontalDivider(color = palette.border, modifier = Modifier.padding(vertical = 8.dp))
                Text(
                    text = "• Folder Jail: ENFORCED ON (symlink & traversal protection)\n" +
                        "• .git / .gitmodules / .gitattributes: WRITE-PROTECTED\n" +
                        "• Tokens encrypted at rest via Android Keystore + Tink AEAD",
                    color = palette.muted,
                    fontSize = 12.sp
                )
            }
        }

        item {
            RicogateCard(title = "Battery & Background Reliability", subtitle = "Play-compliant manual settings guide") {
                Text(
                    text = if (isIgnoringBatteryOptimizations) {
                        "Battery optimization exemption is active — foreground tunnel will stay responsive."
                    } else {
                        "To prevent Android Doze from pausing your tunnel mid-session, set Ricogate MCP to Unrestricted in Battery Settings."
                    },
                    color = palette.muted,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = callbacks.onOpenBatterySettings,
                    shape = RoundedCornerShape(palette.radiusSm),
                    border = BorderStroke(1.dp, palette.border)
                ) {
                    Text("Open Battery Optimization Settings", color = palette.gold, fontSize = 12.sp)
                }
            }
        }

        item {
            RicogateCard(title = "OAuth 2.1 Session Revocation", subtitle = "Workspace-scoped tokens") {
                OutlinedButton(
                    onClick = callbacks.onRevokeAllOAuth,
                    shape = RoundedCornerShape(palette.radiusSm),
                    border = BorderStroke(1.dp, palette.err.copy(alpha = 0.7f))
                ) {
                    Text("Revoke All Authorized Clients", color = palette.err, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun ConsoleTab(
    state: RicogateUiState,
    callbacks: RicogateScreenCallbacks
) {
    val palette = LocalRicogatePalette.current
    var showLicenses by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            RicogateCard(title = "Dashboard Theme", subtitle = "6 desktop CSS palettes") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RicogateThemeId.entries.forEach { id ->
                        val selected = state.themeId == id
                        val label = id.name.replace('_', ' ')
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(palette.radiusSm))
                                .border(
                                    width = 1.dp,
                                    color = if (selected) palette.gold else palette.border,
                                    shape = RoundedCornerShape(palette.radiusSm)
                                )
                                .background(if (selected) palette.gold.copy(alpha = 0.14f) else palette.cardElevated)
                                .clickable { callbacks.onSelectTheme(id) }
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (selected) palette.gold else palette.text,
                                fontSize = 11.sp,
                                fontFamily = RicogateFonts.CodeMono
                            )
                        }
                    }
                }
            }
        }

        item {
            RicogateCard(title = "Standby Auto-Pause", subtitle = "Stops tunnel & FGS after idle timeout") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(15, 30, 60, 0).forEach { mins ->
                        val selected = state.standbyTimeoutMinutes == mins
                        OutlinedButton(
                            onClick = { callbacks.onSelectStandbyMinutes(mins) },
                            shape = RoundedCornerShape(palette.radiusSm),
                            border = BorderStroke(1.dp, if (selected) palette.gold else palette.border),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (mins == 0) "Off" else "${mins}m",
                                color = if (selected) palette.gold else palette.muted,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }

        item {
            RicogateCard(title = "Open Source Licenses & AGPL-3.0", subtitle = "AGPL-3.0-only · Preserved Attributions") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { showLicenses = !showLicenses },
                        shape = RoundedCornerShape(palette.radiusSm),
                        border = BorderStroke(1.dp, palette.border)
                    ) {
                        Text(if (showLicenses) "Hide Licenses" else "Open Source Licenses", color = palette.text, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { callbacks.onOpenUrl(OAuthConsentHtml.AGPL_SOURCE_URL) },
                        shape = RoundedCornerShape(palette.radiusSm),
                        border = BorderStroke(1.dp, palette.gold.copy(alpha = 0.6f))
                    ) {
                        Text("Source Repo", color = palette.gold, fontSize = 12.sp)
                    }
                }
                if (showLicenses) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = OPEN_SOURCE_NOTICE_TEXT,
                        color = palette.muted,
                        fontFamily = RicogateFonts.CodeMono,
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp
                    )
                }
            }
        }

        item {
            RicogateCard(title = "Live Console", subtitle = "${state.consoleLogs.size} entries") {
                if (state.consoleLogs.isEmpty()) {
                    Text("No logs yet.", color = palette.muted, fontFamily = RicogateFonts.CodeMono, fontSize = 11.sp)
                } else {
                    state.consoleLogs.take(40).forEach { entry ->
                        Text(
                            text = "[${entry.level}] ${entry.message}",
                            color = if (entry.level == "WARN") palette.gold else palette.text,
                            fontFamily = RicogateFonts.CodeMono,
                            fontSize = 11.sp
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun RicogateCard(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    val palette = LocalRicogatePalette.current
    Surface(
        color = palette.card,
        shape = RoundedCornerShape(palette.radius),
        border = BorderStroke(1.dp, palette.border),
        modifier = Modifier
            .fillMaxWidth()
            .ricogateCardTopSheen(palette)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(title, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(subtitle, color = palette.muted, fontSize = 11.sp)
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun GradientActionButton(
    text: String,
    palette: RicogatePalette,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(palette.radiusSm))
            .background(palette.primaryButtonBrush)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = palette.btnText,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun StatusDotPill(
    label: String,
    dotColor: Color,
    palette: RicogatePalette
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .border(1.dp, palette.border, RoundedCornerShape(999.dp))
            .background(palette.card)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = label,
            color = palette.text,
            fontFamily = RicogateFonts.CodeMono,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun SecurityToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    palette: RicogatePalette
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = palette.muted, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.btnText,
                checkedTrackColor = palette.gold
            )
        )
    }
}

private const val OPEN_SOURCE_NOTICE_TEXT = """Ricogate MCP Android
Copyright (C) 2026 Shashank Agrahari (doc-shashank)
Licensed under GNU AGPL-3.0-only.
Source: https://github.com/doc-shashank/ricogate-mcp

Third-Party Attributions:
• Kotlin, Coroutines, Serialization, Ktor, AndroidX, Jetpack Compose, DataStore, Google Tink — Apache-2.0
• Eclipse JGit — Eclipse Distribution License 1.0 (BSD-3-Clause)
• Tailscale tsnet — BSD-3-Clause (when bundled via tunnel-go JNI libtsnet_tunnel.so)
• Cinzel Decorative, Plus Jakarta Sans, JetBrains Mono — SIL OFL 1.1
• Upstream Easy MCP — MIT License, Copyright (c) 2026 Anh Phong"""
