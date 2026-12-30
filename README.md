# Ricogate MCP Android (`ricogate-android`)

**Your web & mobile AI, working on your Android files. Nothing else.**

> [!IMPORTANT]
> **v0.0.32 is an active pre-release.** Ricogate MCP Android is currently under active development, and features, behavior, or documentation may change.

> [!NOTE]
> **Ricogate MCP Android** is the native Kotlin, Ktor CIO, and Jetpack Compose port of **[Ricogate MCP](https://github.com/doc-shashank/ricogate-mcp)**. It runs a local-first Streamable HTTP MCP server on `127.0.0.1:2107` with encrypted BYO-account HTTPS tunneling so you can connect **Gemini Android / Gemini Web**, **Claude**, or **ChatGPT** custom MCP connectors directly to on-device folders.

- Connects an on-device Android folder to **Gemini**, **Claude**, or **ChatGPT** using the official Model Context Protocol (MCP) Streamable HTTP transport (`2025-11-25`).
- Zero arbitrary shell execution and zero runtime binary downloads.
- Encrypted token & OAuth vault backed by **Android Keystore + Google Tink (`AES256_GCM`)**.
- Native **Jetpack Compose** control app with 6 desktop-matched themes, live inline diffs, 1-Tap Undo, persistent notification controls, and a Quick Settings tile.

## Safe by Default

- **Folder Jail is always on.** The AI can only access your selected workspace folder (and any explicitly mounted `@alias` roots). Path traversal, out-of-root symlinks, and `.git` internals are blocked.
- **Secret Guard is on by default.** Files like `.env*`, private keys, `.ssh/*`, and `.aws/credentials` stay hidden (live-toggleable from the **Security** tab).
- **Zero arbitrary shell execution.** Unlike the desktop server, the Android port never exposes a shell execution tool.
- **1-Tap Undo is built in.** Every file edit, write, delete, move, or `batch` operation records a conflict-checked snapshot you can revert from the **Calls** tab or the persistent notification.
- **Read-Only mode & Standby Auto-Pause.** Freeze all writes with one tap from the app or notification shade, and let `StandbyWatcher` automatically pause the server and tunnel after idle timeout (default 30 minutes).

---

## Distribution Flavors

| Feature | `play` Flavor (`com.ricogate.mcp`) | `direct` Flavor (`com.ricogate.mcp.direct`) |
|---|---|---|
| **Storage Access** | Storage Access Framework (SAF) scoped-tree picker with bidirectional write-back | SAF **plus** optional All Files Access (`MANAGE_EXTERNAL_STORAGE`) for direct filesystem access |
| **Pure-Java Git (`git` tool)** | Hidden (SAF-only roots do not expose native `.git` trees) | Enabled via embedded Eclipse JGit (`status`, `diff`, `log`, `branches`) |
| **HTTPS Tunnels** | Tailscale `tsnet` Funnel (`:443`) via build-time `libtsnet_tunnel.so` | Tailscale `tsnet` Funnel **plus** optional build-time `libcloudflared.so` (Cloudflare Named & Dev Quick tunnels) |
| **Restricted Permissions** | None (Play-compliant; manual Battery Optimization settings link only) | Optional `MANAGE_EXTERNAL_STORAGE` (sideload / GitHub release) |

---

## Quickstart

1. **Install & pick a workspace folder:**
   - Open **Ricogate MCP** on Android and tap **Pick SAF Folder** (or **Enable Direct FS** → **Pick Direct FS** on the `direct` flavor).
2. **Start the local MCP server & tunnel:**
   - Tap **Start** in the top bar (or toggle the **Ricogate MCP** Quick Settings tile).
   - If using **Tailscale `tsnet` Funnel** (default), tap the sign-in link shown in the **Workspace** tab once to authorize your own Tailscale account with Funnel enabled on port `443`.
3. **Copy your MCP endpoint URL:**
   - Copy the `https://<your-device>.ts.net/w/ws_default/mcp` URL from the **Workspace** tab.
4. **Connect your AI:**
   - Paste the URL into the custom MCP connector in Gemini, Claude, or ChatGPT.
   - Verify the **6-character code** on the consent screen and tap **Approve** directly in the heads-up Android notification (or in the **Security** tab).

---

## Sharing Options (BYO-Account Tunnels)

- **Tailscale `tsnet` Funnel (Recommended / Default):** Keeps a stable `https://<node>.ts.net` URL across restarts, supports SSE / Streamable HTTP streaming on port `443`, and runs inside the app via build-time `libtsnet_tunnel.so` (Go `-buildmode=c-shared` + NDK JNI).
- **Cloudflare Named Tunnel (`direct` flavor only):** Bring your own Cloudflare tunnel token (`:443`, SSE supported) when build-time `libcloudflared.so` is packaged.
- **Cloudflare Quick Tunnel (`direct` flavor, Dev / Testing Only):** Ephemeral `trycloudflare.com` URL for local testing (SSE unsupported, enforces `429`/`1015` `Retry-After` backoff).
- **Local only (`127.0.0.1:2107`):** Automatically falls back to loopback when no tunnel library is bundled or signed in.

---

## Features

- **14 Sandboxed AI Tools:** Read, outline, list, search, find, summarize, atomically write/edit, delete, move, inspect Git via pure-Java JGit (`direct` flavor), SSRF-safe `fetch_url`, and run parallel `batch_read` / sequential `batch` workflows.
- **Streamable HTTP MCP + OAuth 2.1:** Workspace-scoped `/w/ws_default/mcp` and legacy `/mcp` routes, RFC 9728 / RFC 8414 discovery, PKCE `S256`, 6-character verification code consent, sliding-window rate limits, and one-tap revocation.
- **Compose Control App (4 Tabs, 6 Themes):** **Workspace**, **Calls** (with intraline word diffs and 1-Tap Undo), **Security**, and **Console** (with **Original Dark**, **Original Light**, **Olive**, **Purple**, **Blue**, and **Yellow** themes synced to the OAuth consent page).
- **Foreground Service & Quick Settings Tile:** `specialUse` foreground service with **Undo Last**, **Read-Only**, and **Stop** notification actions plus a Quick Settings tile and idle **Standby Auto-Pause**.
- **SAF Bidirectional Mirroring:** Safely mirrors SAF document trees into an app-private workspace cache (respecting Secret Guard and size/count caps) and writes creations, edits, deletions, and Undo reverts back to the user's SAF folder.

---

## Build Guide

### Repository Layout

```text
Ricogate_MCP_android_port/
├── modules/
│   ├── app/               # Pure Android source (:app) — no build/ or .so files inside src/
│   ├── core/              # Pure JVM Kotlin source (:core)
│   └── tunnel-go/         # Go + C JNI source for libtsnet_tunnel.so
├── build/                 # [gitignored] All ephemeral Gradle intermediates & reports (build/app, build/core)
├── artifacts/             # [gitignored] Persistent generated outputs (survives `gradlew clean`)
│   ├── packages/          #   Assembled APKs & AABs (+ .sha256 / optional mapping zips)
│   └── native/            #   Compiled .so libraries (jniLibs/<abi>/, directJniLibs/<abi>/)
├── docs/                  # Architecture, security, tool & build guides
└── gradle/                # Gradle wrapper & version catalog
```

### Prerequisites

- **JDK 21** (Gradle Kotlin toolchain is pinned to JDK 21, targeting JVM 17 bytecode).
- **Android SDK** (`compileSdk 35`, `targetSdk 35`, `minSdk 26` / Android 8.0+). Point `ANDROID_HOME` or `local.properties` (`sdk.dir=...`) at your SDK.
- **Go 1.23+ (1.26+ recommended)** and **Android NDK r28+ (r30 LTS recommended)** — required only if you want built-in **Tailscale `tsnet` Funnel** support (`libtsnet_tunnel.so`). Compiled `.so` binaries are gitignored and generated from `modules/tunnel-go/` into `artifacts/native/jniLibs/<abi>/`; if omitted, builds and unit tests still succeed and the app falls back to **Local Only (`127.0.0.1:2107`)**.

### 1. Build Native Tailscale JNI Library (`modules/tunnel-go/`)

Compile 16 KB page-aligned `libtsnet_tunnel.so` into `artifacts/native/jniLibs/<abi>/`:

```powershell
# Windows PowerShell — single ABI for modern ARM64 phones (recommended for low disk usage)
cd modules\tunnel-go
.\build-so.ps1 -Abis arm64-v8a

# Or build both arm64-v8a and x86_64 (for emulators / universal builds)
.\build-so.ps1
```

```bash
# Linux / macOS
cd modules/tunnel-go
./build-so.sh arm64-v8a    # single ABI
./build-so.sh              # arm64-v8a + x86_64
```

### 2. Assemble a Signed Debug APK (Fast / Slim Local Workflow)

Debug builds are automatically signed with your Android debug keystore (`~/.android/debug.keystore`) and install cleanly side-by-side with release builds (`com.ricogate.mcp.direct.debug`):

```powershell
# Single signed direct debug APK (arm64-v8a only — keeps build/ small)
.\gradlew.bat :app:assembleDirectDebug -Pricogate.abis=arm64-v8a
```

Deliverable output: `artifacts/packages/Ricogate-MCP-Android-v0.0.32-c3-direct-debug.apk` (mirrored automatically from `build/app/outputs/apk/direct/debug/`).

### 3. Full Test Suite, Play Flavor & Release Builds

```powershell
# Pure-JVM :core tests
.\gradlew.bat :core:test

# Android unit tests (direct only, or both flavors)
.\gradlew.bat :app:testDirectDebugUnitTest
.\gradlew.bat :app:testPlayDebugUnitTest :app:testDirectDebugUnitTest

# Assemble all universal debug APKs (omitting -Pricogate.abis packages all present ABIs)
.\gradlew.bat :app:assemblePlayDebug :app:assembleDirectDebug

# Assemble release APKs / AABs (R8 minification + resource shrinking enabled)
.\gradlew.bat :app:assembleDirectRelease
.\gradlew.bat :app:assemblePlayRelease
.\gradlew.bat :app:bundlePlayRelease
```

Release signing is optional and read from a gitignored `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) at the repository root or via `RICOGATE_KEYSTORE_PATH`, `RICOGATE_KEYSTORE_PASSWORD`, `RICOGATE_KEY_ALIAS`, and `RICOGATE_KEY_PASSWORD`. Without signing credentials, release APKs build unsigned; debug APKs are always debug-signed.

### Keeping Build & Artifact Size Low

- **Build one flavor & ABI locally:** Passing `-Pricogate.abis=arm64-v8a` and assembling only `:app:assembleDirectDebug` avoids duplicating `x86_64` `.so` files and 4-variant intermediates/R8 mappings across `build/`.
- **Clean caches without losing APKs or `.so` libs:** Running `.\gradlew.bat clean` (or `closing android` from the workspace `scripts/` REPL) wipes ephemeral `build/` intermediates and reports while preserving `artifacts/packages/` and `artifacts/native/`.
- **Workspace scripts (`../scripts/`):** If you use the Ricogate workspace scripts, configure local artifact behavior via `a artifacts show`, `a artifacts preset direct-debug|slim|full`, `a artifacts set <key> <value>`, and `a artifacts prune`.

---

## Documentation

- [Release Notes](RELEASE_NOTES.md): changelog and version history.
- [Tools Reference](docs/TOOLS.md): all 14 tools, schemas, annotations, and capabilities.
- [App UI, Foreground Service & Tunnels](docs/APP_AND_TUNNELS.md): Compose dashboard, themes, notifications, Quick Settings tile, standby, and tunnel policies.
- [Security Model](docs/SECURITY.md): OAuth 2.1, Folder Jail, Secret Guard, KeyStore Vault, SAF isolation, and SSRF hardening.
- [Build, Flavors & Configuration](docs/BUILD_AND_CONFIG.md): Gradle tasks, `play` vs `direct` flavors, native JNI builds, and on-device storage.
- [Tool Authoring Guide](docs/TOOL_AUTHORING.md): how to add or modify tools in `:core` with full parity.

---

## License & Copyright

- **GNU Affero General Public License v3.0 (`AGPL-3.0-only`)** — Copyright (C) 2026 [Shashank Agrahari (doc-shashank)](https://github.com/doc-shashank). See [LICENSE](LICENSE) and [NOTICE](NOTICE).
- Derived conceptually from [Ricogate MCP](https://github.com/doc-shashank/ricogate-mcp) (`AGPL-3.0-only`) and [Easy MCP](https://github.com/doc-shashank/easy-mcp) (MIT, Copyright (c) 2026 Anh Phong). Third-party open-source attributions are preserved in [NOTICE](NOTICE).
