# Ricogate MCP Android Release Notes

## Ricogate MCP Android v0.0.2

### What's New in v0.0.2

- **GitHub Actions CI, Native NDK Checks & Security Automation:**
  - Added multi-module CI (`.github/workflows/ci.yml`) running pure-JVM `:core:test`, both Android unit test flavors (`play` and `direct`), debug APK assembly with automated Play-flavor manifest/permission verification, and `tunnel-go` tests (`go vet` + `go test -race`).
  - Added path-filtered native JNI build verification (`.github/workflows/tunnel-native.yml`) that rebuilds `libtsnet_tunnel.so` (`arm64-v8a`, `x86_64`) via Android NDK and asserts 16 KB ELF page-size alignment (`0x4000`).
  - Added automatic SemVer Git tag creation (`.github/workflows/auto-tag.yml`) on `main` whenever `versionName` in `app/build.gradle.kts` strictly increases (creates annotated `v<version>` tags without publishing a GitHub Release during pre-release).
  - Added CodeQL (`java-kotlin`, `go`) + `govulncheck` workflow (`.github/workflows/security.yml`) and Dependabot (`.github/dependabot.yml`) for Gradle, Go modules, and GitHub Actions.
- **Version Sync:**
  - Bumped `versionCode` to `2` and `versionName` to `0.0.2` across Gradle, `OAuthManager`, `McpServer`, `ToolRegistry`, and documentation.

---

## Ricogate MCP Android v0.0.1

**Ricogate MCP Android v0.0.1** is the initial release of the native Android port of [Ricogate MCP](https://github.com/doc-shashank/ricogate-mcp), bringing local-first MCP file access, workspace-scoped OAuth 2.1, and BYO-account HTTPS tunneling to Android devices.

### What's Included in v0.0.1

- **Local Streamable HTTP MCP Server (`:core`, Ktor CIO on `127.0.0.1:2107`):**
  - Supports MCP protocol versions `2024-11-05`, `2025-03-26`, `2025-06-18`, and `2025-11-25`.
  - Exposes workspace-scoped (`/w/ws_default/mcp`, `/w/ws_<id>/mcp`) and legacy (`/mcp`) Streamable HTTP endpoints (`POST`, `GET` SSE keepalive stream, `DELETE` session teardown), plus optional path-token and `X-Ricogate-Mcp-Token` / `Authorization: Bearer` authentication.
  - Enforces CORS headers, 2 MB MCP JSON-RPC / 64 KB OAuth request body caps, and JSON-RPC 2.0 `202 Accepted` handling for notifications.
- **Workspace-Scoped OAuth 2.1 (PKCE `S256`):**
  - Implements RFC 9728 Protected Resource Metadata and RFC 8414 / OIDC Authorization Server Metadata discovery (root, workspace-scoped, and path-insertion routes).
  - Supports Dynamic Client Registration (`token_endpoint_auth_method: "none"`), PKCE `S256`, 4-tier scope lattice (`mcp`, `mcp:read`, `mcp:write`, `mcp:shell`), refresh token rotation, and sliding-window per-IP/global rate limiting.
  - Pairs a 6-character verification code between the browser consent page (with nonce-based CSP and `X-Frame-Options: DENY`) and a high-priority heads-up Android notification with **Approve** / **Deny** actions so users can authorize connectors without leaving Chrome Custom Tabs.
  - Persists registered clients and SHA-256-hashed active tokens encrypted at rest in Android Keystore + Google Tink (`AES256_GCM`).
- **14 Sandboxed AI Tools Across 5 Categories:**
  - **File Read (6):** `read_files` (single `path`, `paths`, `ranges`, `N|line` output, unique short-name addressing), `file_outline`, `list_directory`, `search_files`, `find_files`, `project_summary`.
  - **File Write (4):** 2-pass atomic `edit_files` (CRLF/UTF-8 BOM preservation, closest-region error hints, rollback), atomic `write_files`, `delete_file`, `move_file`.
  - **Git (1):** Read-only pure-Java Eclipse JGit (`status`, `diff`, `log`, `branches`) on `direct` native-path workspaces.
  - **Web (1):** SSRF-hardened `fetch_url` with HTTPS-only enforcement, private/CGNAT/IPv6-mapped/NAT64 blocking, DNS-pinned TLS + SNI sockets, redirect validation (max 5 hops), 500 KB cap, and HTML-to-Markdown readable text extraction.
  - **Workflow (2):** Parallel `batch_read` and sequential `batch` with unified 1-Tap Undo snapshots.
- **Two Distribution Flavors (`play` & `direct`):**
  - `play` (`com.ricogate.mcp`): Strictly Storage Access Framework (SAF) scoped-tree access with bidirectional write-back (create, update, delete, and Undo revert), zero restricted storage or battery permissions.
  - `direct` (`com.ricogate.mcp.direct`): Adds optional All Files Access (`MANAGE_EXTERNAL_STORAGE`) for direct filesystem + Eclipse JGit access and optional build-time `libcloudflared.so` support.
- **BYO-Account HTTPS Tunnels (`tunnel-go/` + `:app`):**
  - Standard Go `-buildmode=c-shared` + C JNI bridge (`tunnel-go/`) compiling 16 KB page-aligned `libtsnet_tunnel.so` (`arm64-v8a`, `x86_64`) for Tailscale `tsnet` Funnel (`:443`) with Android DNS fallback and SSE flushing — zero `gomobile` dependency and zero runtime binary downloads.
  - Optional `direct`-flavor Cloudflare Named Tunnel (BYO token) and Dev/Testing-only Quick Tunnel support with `429`/`1015` `Retry-After` parsing.
- **Native Jetpack Compose App, Themes & Background Controls:**
  - 4-tab control UI (**Workspace**, **Calls**, **Security**, **Console**) with intraline `WordDiffEngine` snippets and conflict-checked 1-Tap Undo (`SnapshotStore`, 30 entries / 20 MB cap).
  - 6 desktop-matched themes (**Original Dark**, **Original Light**, **Olive**, **Purple**, **Blue**, **Yellow**) synchronized with the served OAuth consent HTML.
  - `specialUse` foreground service (`McpForegroundService`) with **Undo Last**, **Read-Only**, and **Stop** notification actions, `RicogateTileService` Quick Settings tile, and configurable **Standby Auto-Pause** (`StandbyWatcher`).
- **Licensing & Attribution:**
  - Licensed under **GNU Affero General Public License v3.0 (`AGPL-3.0-only`)** with preserved third-party and upstream attributions in `NOTICE` and an in-app **Open Source Licenses** viewer.
