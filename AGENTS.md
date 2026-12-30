# AGENTS.md

Guidance for coding agents working in `ricogate-android` (`Ricogate MCP Android`).

## Project Overview

Ricogate MCP Android is a **Kotlin + Ktor CIO + Jetpack Compose** Android port of Ricogate MCP split into three pure-source modules under `modules/` (with ephemeral Gradle builds in `build/` and deliverables/native `.so` outputs in `artifacts/`):
- **`:core` (`modules/core/`)** — Pure JVM Kotlin library (`kotlin("jvm")`, zero Android SDK dependencies) containing the Ktor CIO Streamable HTTP MCP server, OAuth 2.1 engine, 14-tool registry (with pure-Java Eclipse JGit), security guards, 2-pass edit engine, Undo snapshot store, theme specs, and tunnel/standby policies.
- **`:app` (`modules/app/`)** — Android application (`compileSdk 35`, `minSdk 26`, JDK 21 toolchain targeting JVM 17) with two distribution flavors (`play` and `direct`), `McpForegroundService`, `NotificationController`, `RicogateTileService`, `SafWorkspaceFs`, `AndroidDirectStorage`, `KeyStoreVault` (Android Keystore + Tink AEAD), `SettingsStore` (DataStore), tunnel providers, and the 4-tab Jetpack Compose UI.
- **`modules/tunnel-go/`** — Standard Go `-buildmode=c-shared` + C JNI (`jni_android.c`) Tailscale `tsnet` Funnel (`:443`) reverse proxy compiled at build time into gitignored `artifacts/native/jniLibs/<abi>/libtsnet_tunnel.so`.

## Commands

Run Gradle tests and builds from the repository root (requires JDK 21 and Android SDK):

```powershell
# Pure-JVM core test suite (fast, no Android SDK runtime needed)
.\gradlew.bat :core:test

# Android unit tests for both distribution flavors
.\gradlew.bat :app:testPlayDebugUnitTest :app:testDirectDebugUnitTest

# Assemble debug APKs for both flavors
.\gradlew.bat :app:assemblePlayDebug :app:assembleDirectDebug
```

Run Go tunnel contract tests or rebuild the native `.so` libraries:

```powershell
cd modules\tunnel-go
go test ./...
.\build-so.ps1      # Windows (or ./build-so.sh on Linux/macOS)
```

On Linux/macOS, replace `.\gradlew.bat` with `./gradlew`.

## Architecture Map

- **`:core` (`modules/core/src/main/kotlin/com/ricogate/mcp/`)**:
  - `security/CodedError.kt` — Structured `CodedError(code, message, details, cause)` runtime exception.
  - `security/PathGuard.kt` — Multi-root folder jail (`primaryRoot` + `@alias` `MountedRoot`s), component-by-component symlink & dangling-symlink resolution (40-hop cap), per-root read-only enforcement, `.git`/`.gitmodules`/`.gitattributes` write guards, recursive directory guards (`assertDirHasNoSensitiveFiles`, `assertDirHasNoGitInternal`).
  - `security/SecretGuard.kt` — Sensitive filename/path detection (`.env*`, private keys, `.ssh/*`, `.aws/credentials`, etc.) with safe template allowlist (`.env.example`, `*.pub`, etc.) and `.git` internal segment detection.
  - `security/NetworkGuard.kt` — SSRF validator (`validateFetchUrlWithIps`, `resolveAndValidateRedirect`, IPv4/IPv6/IPv6-mapped/NAT64/CGNAT/Tailscale/loopback checks) and `SlidingWindowRateLimiter`.
  - `security/OutputBudget.kt` — Longest-first secret redaction, primary/`@alias` host-path redaction, and UTF-16 surrogate-safe head/tail character budgeting (`safePrefix`, `safeSuffix`, `redactAndBudget`).
  - `auth/Scopes.kt` — 4-tier scope lattice (`mcp`, `mcp:read`, `mcp:write`, `mcp:shell`).
  - `auth/OAuthManager.kt` — Workspace-scoped OAuth 2.1 + PKCE `S256`, RFC 9728/8414 metadata, 6-char verification codes, SHA-256 token hashing, refresh token rotation, workspace/client revocation, and state serialization/restoration.
  - `server/McpServer.kt` — `McpProtocol` route/version negotiation (`2024-11-05` .. `2025-11-25`) and `Application.ricogateMcpModule(...)` Ktor routing for OAuth discovery/flow and Streamable HTTP `/mcp` (`POST`, `GET` SSE, `DELETE`).
  - `tools/ToolRegistry.kt` — `AndroidToolRegistry`, `ORDERED_ANDROID_TOOL_NAMES` (14 tools), `WorkspaceFs` (`DirectWorkspaceFs` / `SafWorkspaceFsStub`), `PinnedIpSslSocketFactory` HTTPS fetcher, HTML-to-Markdown converter, JGit inspection, and `batch_read`/`batch` engines.
  - `tools/EditEngine.kt` — 2-pass atomic multi-file search/replace engine with CRLF majority preservation, UTF-8 BOM preservation, closest-region / multi-match diagnostics, FUSE/sdcardfs atomic write fallback, and mid-write rollback.
  - `tools/SnapshotStore.kt` — Synchronized in-memory ring buffer (30 entries / 20 MB cap) with SHA-256 conflict checks and atomic revert.
  - `service/StandbyAndTunnel.kt` — `TunnelMode`, `TunnelPolicy` (BYO config validation, `429`/`1015` `Retry-After` parser), and `StandbyWatcher`.
  - `theme/RicogateThemes.kt` — 6 desktop-matched theme palettes (`ORIGINAL_DARK`, `ORIGINAL_LIGHT`, `OLIVE`, `PURPLE`, `BLUE`, `YELLOW`) and nonce-CSP OAuth consent HTML renderer (`OAuthConsentHtml`).
- **`:app` (`modules/app/src/main/java/com/ricogate/mcp/`)**:
  - `MainActivity.kt` — Compose host, SAF `OpenDocumentTree` picker, Direct FS path picker (`direct` flavor), runtime notification permission prompt, and Play-compliant manual battery settings launcher.
  - `service/McpForegroundService.kt` — `specialUse` foreground service hosting Ktor CIO on `127.0.0.1:2107`, `OAuthManager`, `SnapshotStore`, `StandbyWatcher`, and tunnel lifecycles.
  - `service/NotificationController.kt` — Persistent service notification (`Undo Last`, `Read-Only`, `Stop`) and high-priority heads-up OAuth consent notifications.
  - `service/RicogateTileService.kt` — Quick Settings tile for 1-tap start/stop.
  - `state/RicogateAppStore.kt` — `StateFlow`-backed UI state, `CallLogEntry`, `ConsoleLogEntry`, and `WordDiffEngine` LCS intraline diffing.
  - `storage/SafWorkspaceFs.kt` — `SafTreeIndex` + SAF document-tree sync to app-private cache with bidirectional write-back (`onFilesMutated`).
  - `storage/AndroidDirectStorage.kt` — Flavor-gated (`BuildConfig.ALLOW_DIRECT_STORAGE`) All Files Access & `DirectWorkspaceFs` bridge.
  - `storage/KeyStoreVault.kt` — Android Keystore + Google Tink `AES256_GCM` AEAD encrypted storage for workspace tokens, OAuth state, and Cloudflare tokens.
  - `storage/SettingsStore.kt` — Jetpack DataStore Preferences for non-secret settings and workspace pointers.
  - `tunnel/TsnetNativeBridge.kt` & `tunnel/TunnelProviders.kt` — JNI bridge (`TsnetBridgeBackend`) + `TsnetTunnelProvider` and `CloudflareTunnelProvider`.
  - `ui/screens/RicogateAppScreen.kt` & `ui/theme/RicogateComposeTheme.kt` — 4-tab Jetpack Compose dashboard and custom theme rendering.
- **`modules/tunnel-go/`**:
  - `tunnel.go`, `jni_android.c`, `tunnel_contract_test.go`, `build-so.ps1`, `build-so.sh` — Go `tsnet` Funnel reverse proxy and JNI exports (`tsnetStart`, `tsnetPublicURL`, `tsnetAuthURL`, `tsnetLastError`, `tsnetStop`).

## Hard Invariants (Enforced by Tests)

1. **Pure-JVM `:core`**: Never import `android.*` or `androidx.*` classes in `:core`. Keep core security, MCP protocol, OAuth, edit, snapshot, and tool logic testable via `./gradlew :core:test`.
2. **Strict `play` vs `direct` flavor separation**:
   - Never add `MANAGE_EXTERNAL_STORAGE`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, or `android:extractNativeLibs="true"` to `modules/app/src/main/AndroidManifest.xml` or `modules/app/src/play/AndroidManifest.xml`.
   - `play` flavor must keep `ALLOW_DIRECT_STORAGE = false`, `ALLOW_BUNDLED_CLOUDFLARED = false`, and `useLegacyPackaging = false`.
3. **Zero runtime binary downloads & zero arbitrary shell**: Never download executables (`cloudflared`, `tsnet`, etc.) at runtime, and never expose arbitrary shell execution tools on Android.
4. **16 KB page-size alignment**: All native `.so` builds in `modules/tunnel-go/` must pass `-Wl,-z,max-page-size=16384`.
5. **Coded errors**: Throw `CodedError(code, message)` for expected failure modes (`VALIDATION_ERROR`, `OUTSIDE_JAIL`, `SECRET_BLOCKED`, `GIT_PROTECTED`, `READ_ONLY`, `NOT_FOUND`, `ALREADY_EXISTS`, `EDIT_NOT_FOUND`, `EDIT_AMBIGUOUS`, `BINARY_FILE`, `AMBIGUOUS_PATH`, `CONFLICT`, `SSRF_BLOCKED`, `DNS_LOOKUP_FAILED`, `TOO_MANY_REDIRECTS`, `UNSUPPORTED`).
6. **Tool parity**: Read `docs/TOOL_AUTHORING.md` before adding or modifying any tool in `ToolRegistry.kt`. Update `ORDERED_ANDROID_TOOL_NAMES`, `ALL_DESCRIPTORS`, `dispatchTool`, `McpForegroundService.inferCategory`, `docs/TOOLS.md`, `README.md`, and `:core` tests.

## Security & Hygiene Rules

- **Fail-closed defaults**: Folder Jail is always ON, Secret Guard defaults to ON, `android:allowBackup="false"`, and Read-Only can be enforced dynamically via `readOnlyProvider`.
- **SAF write-back & Undo parity**: Every file mutation (including `batch` and `SnapshotStore.revert`) must notify `WorkspaceFs.onFilesMutated(mutatedRelPaths, deletedRelPaths)` so SAF-backed workspaces stay synchronized.
- **Output redaction & budgeting**: Every tool result (including errors) must pass through `OutputBudget.redactAndBudget` so bearer tokens/secrets and raw Android host paths never leak.
- **SSRF DNS pinning**: Never bypass `NetworkGuard.validateFetchUrlWithIps` or `PinnedIpSslSocketFactory` in `fetch_url`; always disable automatic redirects (`instanceFollowRedirects = false`) and revalidate every hop.
- **OAuth consent hardening**: Keep `Cache-Control: no-store`, `X-Frame-Options: DENY`, and per-response nonce CSP (`frame-ancestors 'none'`) on consent pages, and verify bearer tokens with `OAuthManager.constantTimeEquals`.

## Testing Conventions

- **`:core` tests (`modules/core/src/test/kotlin/com/ricogate/mcp/`)** use JUnit 5 (`useJUnitPlatform()`), `kotlinx-coroutines-test`, and `ktor-server-test-host` (`testApplication`). Prefer `@TempDir` for isolated filesystem/JGit tests and injectable clocks (`nowMs`) / `urlFetcher` lambdas for deterministic tests.
- **`:app` tests (`modules/app/src/test/kotlin/com/ricogate/mcp/`)** test pure-Kotlin app-layer contracts (`SafTreeIndex`, `RicogateAppStore`, `WordDiffEngine`, `TsnetTunnelProvider` with mock `TsnetBridgeBackend`, `CloudflareTunnelProvider` output parsing, and manifest/flavor compliance) on both `play` and `direct` flavors.
- **`modules/tunnel-go/` tests** verify Go-side `tsnetBridge` lifecycle and contract invariants via `go test ./...`.
- **Keep version pinned to `modules/app/build.gradle.kts`** (`0.0.32`) unless a version bump is explicitly requested.
