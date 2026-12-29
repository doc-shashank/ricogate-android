# Ricogate MCP Android — App UI, Foreground Service & Tunnels

## Jetpack Compose Dashboard (4 Tabs)

The native Android app (`RicogateAppScreen.kt`) mirrors the desktop Ricogate MCP workflow in four bottom-navigation tabs with a persistent `RICOGATE` brand topbar (`LIVE` / `PAUSED` / `OFF` status pill + **Start** / **Stop** toggle):

- **Workspace Tab:**
  - **Active Workspace:** Displays the mounted workspace path and storage mode (`SAF (Scoped Tree)` or `Direct FS + JGit`). Tap **Pick SAF Folder** on any flavor, or **Enable Direct FS** / **Pick Direct FS** (with quick paths for `Documents`, `Download`, `Internal`, or a custom path) on the `direct` flavor.
  - **Gemini @ Connector Endpoint:** Shows the active endpoint (`https://<tunnel>/w/ws_default/mcp` or `http://127.0.0.1:2107/w/ws_default/mcp`) with **Copy URL**, **Copy Token**, and **Rotate** actions.
  - **HTTPS Tunnel (BYO Account):** Switch between **Tailscale `tsnet` Funnel**, **Cloudflare Named Tunnel**, and **Cloudflare Quick Tunnel (Dev / Testing Only)**, view interactive Tailscale sign-in links, or save a BYO Cloudflare tunnel token (stored encrypted in `KeyStoreVault`).
- **Calls Tab:**
  - Real-time feed of the last 100 tool calls, color-coded by category (`File Read`, `File Write`, `Git`, `Web`, `Workflow`).
  - Inline word-level diffs powered by `WordDiffEngine` (LCS token diffing with highlighted removals and additions) for `edit_files` and `write_files` overwrites.
  - **1-Tap Undo** button on every snapshot-backed call (transitions to `REVERTED` after conflict-checked restoration and SAF write-back).
- **Security Tab:**
  - **Pending OAuth 2.1 Approvals:** Lists active 6-character verification codes with **Approve** / **Deny** buttons (mirrors the heads-up notification).
  - **Fail-Closed Guardrails:** Live toggles for **Read-Only Mode** and **Secret Guard**, plus status indicators for Folder Jail, `.git` write protection, and KeyStore + Tink encryption.
  - **Battery & Background Reliability:** Play-compliant status check and direct link to Android's Battery Optimization settings (never requests `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
  - **OAuth 2.1 Session Revocation:** One-tap **Revoke All Authorized Clients** button.
- **Console Tab:**
  - **Dashboard Theme:** Switch across all **6 desktop-matched palettes** — **Original Dark**, **Original Light**, **Olive**, **Purple**, **Blue**, and **Yellow** — immediately updating both the Compose UI and the served OAuth consent HTML page.
  - **Standby Auto-Pause:** Choose idle auto-pause timeout (`15m`, `30m`, `60m`, or `Off`).
  - **Open Source Licenses & AGPL-3.0:** Expandable in-app `NOTICE` viewer and link to the source repository.
  - **Live Console:** Ring-buffered server, tunnel, OAuth, and Undo event log (up to 200 entries).

---

## Foreground Service, Notifications & Quick Settings Tile

- **`McpForegroundService` (`foregroundServiceType="specialUse"`):**
  - Hosts the Ktor CIO HTTP server on `127.0.0.1:2107`, OAuth state, `SnapshotStore`, `StandbyWatcher`, and active tunnel provider.
  - Maintains a low-importance persistent notification (`ricogate_mcp_service`, ID `2107`) displaying workspace name, tunnel status, and latest tool call, with three quick actions: **Undo Last**, **Read-Only: ON/OFF**, and **Stop**.
- **Heads-Up OAuth Consent Notification (`ricogate_mcp_oauth`):**
  - High-importance notification displaying the client name, workspace, requested scopes, and **6-character verification code** with **Approve** and **Deny** action buttons so you can approve connectors without switching away from Chrome Custom Tabs.
- **Quick Settings Tile (`RicogateTileService`):**
  - Add the **Ricogate MCP** tile to the Android Quick Settings shade for 1-tap server start/stop and live status subtitles (`Live · Read-Only`, tunnel status, `Paused`, `Stopped`).
- **Standby Auto-Pause (`StandbyWatcher`):**
  - Resets its idle timer on every tool call; if idle for the configured duration (default 30 minutes), cleanly shuts down the tunnel and Ktor server and transitions status to `Paused (Standby)`.

---

## BYO-Account Tunnel Policies (`TunnelPolicy`)

All tunnel providers follow a strict **Bring-Your-Own-Account** and **zero runtime binary download** contract:

| Mode | Availability | Port & Streaming | Requirements & Notes |
|---|---|---|---|
| **Tailscale `tsnet` Funnel** (`TSNET_FUNNEL`) | `play` & `direct` | `:443`, SSE supported | Recommended default. Uses build-time `libtsnet_tunnel.so` (`tunnel-go/`). Supports interactive Tailscale login URL (or optional auth key) and keeps a stable `*.ts.net` hostname. |
| **Cloudflare Named Tunnel** (`CLOUDFLARE_NAMED`) | `direct` only | `:443`, SSE supported | Requires build-time `jniLibs/arm64-v8a/libcloudflared.so` and a user-supplied Cloudflare tunnel token (never hardcoded; rejected if blank). |
| **Cloudflare Quick Tunnel** (`CLOUDFLARE_QUICK_DEV`) | `direct` only | `:443`, SSE **unsupported** | Marked **Dev / Testing Only**. Ephemeral `trycloudflare.com` URL; parses `429`/`1015` `Retry-After` intervals (`XhYmZs` or seconds) and surfaces `RATE_LIMITED` status. |

If a native tunnel library is not bundled in the build, the server cleanly remains reachable locally at `http://127.0.0.1:2107/w/ws_default/mcp` (`NATIVE_LIB_NOT_BUNDLED` / `UNAVAILABLE`).
