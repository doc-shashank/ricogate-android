# Ricogate MCP Android — Build, Flavors & Configuration

## Prerequisites

- **JDK 21** (Gradle Kotlin JVM toolchain is pinned to JDK 21, compiling bytecode to JVM 17).
- **Android SDK** with `compileSdk 35` / `targetSdk 35` / `minSdk 26` (Android 8.0+).
- **Optional (for rebuilding `libtsnet_tunnel.so`):**
  - **Go** 1.23+ (**Go 1.26+ recommended** for Android 16 KB page-size support).
  - **Android NDK** r28+ (**NDK r30 LTS recommended**), via `ANDROID_NDK_HOME` or `$ANDROID_HOME/ndk/<ver>`.

---

## Gradle Commands

Run from the repository root (use `./gradlew` on Linux/macOS):

```powershell
# Pure-JVM core tests (security, OAuth, Ktor MCP server, 14 tools, JGit, EditEngine, snapshots, themes)
.\gradlew.bat :core:test

# Android app unit tests (both distribution flavors)
.\gradlew.bat :app:testPlayDebugUnitTest :app:testDirectDebugUnitTest

# Assemble debug APKs (optionally pass -Pricogate.abis=arm64-v8a to keep local build artifacts small)
.\gradlew.bat :app:assembleDirectDebug -Pricogate.abis=arm64-v8a
.\gradlew.bat :app:assemblePlayDebug :app:assembleDirectDebug

# Assemble release APKs (unsigned unless signing config is provided)
.\gradlew.bat :app:assemblePlayRelease :app:assembleDirectRelease
```

---

## Distribution Flavor Matrix

Defined in `modules/app/build.gradle.kts` under flavor dimension `distribution`:

| Property | `play` Flavor | `direct` Flavor |
|---|---|---|
| `applicationId` (`release`) | `com.ricogate.mcp` | `com.ricogate.mcp.direct` |
| `applicationId` (`debug`) | `com.ricogate.mcp.debug` | `com.ricogate.mcp.direct.debug` |
| `versionName` / `versionCode` | `0.0.32` (`0.0.32-debug` in debug) / `3` | `0.0.32` (`0.0.32-debug` in debug) / `3` |
| `BuildConfig.ALLOW_DIRECT_STORAGE` | `false` | `true` |
| `BuildConfig.ALLOW_BUNDLED_CLOUDFLARED` | `false` | `true` |
| Flavor Manifest (`modules/app/src/<flavor>/AndroidManifest.xml`) | Empty (zero restricted permissions; `useLegacyPackaging = false`) | Adds `MANAGE_EXTERNAL_STORAGE` (and `useLegacyPackaging = true` via Gradle `androidComponents`) |
| Storage Backends | App Sandbox, SAF (`SafWorkspaceFs`) | App Sandbox, SAF, Direct FS (`AndroidDirectStorage` + JGit) |
| Tunnel Providers | Tailscale `tsnet` Funnel | Tailscale `tsnet` Funnel + optional build-time `libcloudflared.so` |

### Build Types (`debug` vs `release`)

- **`debug`**: Appends `.debug` to `applicationId` and `-debug` to `versionName`, overrides launcher/tile labels via `modules/app/src/debug/res/values/strings.xml` (`Ricogate MCP Debug` / `Ricogate Debug`), and installs side-by-side with `release` builds on the same device.
- **`release`**: Enables R8 minification (`isMinifyEnabled = true`) and resource shrinking (`isShrinkResources = true`) using `modules/app/proguard-rules.pro` (preserving `TsnetNativeBridge` JNI exports, `kotlinx.serialization` serializers, and Eclipse JGit translation bundles).
- **Optional Release Signing**: Provide a gitignored `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) at the repository root or set `RICOGATE_KEYSTORE_PATH`, `RICOGATE_KEYSTORE_PASSWORD`, `RICOGATE_KEY_ALIAS`, and `RICOGATE_KEY_PASSWORD`. Without signing credentials, release APKs build unsigned.
- **Artifact Directories (gitignored):**
  - `build/` — All ephemeral Gradle intermediates, dex caches, and test/lint reports (`build/app/`, `build/core/`).
  - `artifacts/packages/` — Assembled APKs and AABs (mirrored from `build/app/outputs/`, preserved across `gradlew clean`).
  - `artifacts/native/` — Compiled `.so` native libraries (`jniLibs/<abi>/`, `directJniLibs/<abi>/`), kept completely outside `modules/app/src/`.

---

## Native Libraries (`modules/tunnel-go/` & Optional `cloudflared`)

### Tailscale `tsnet` Funnel (`libtsnet_tunnel.so`)

Compiled native `.so` binaries are **gitignored** (only `modules/tunnel-go/` sources are tracked) and compiled via standard Go `-buildmode=c-shared` + C JNI (`modules/tunnel-go/jni_android.c`, zero `gomobile` dependency) with `-Wl,-z,max-page-size=16384` (16 KB page alignment). If omitted, Gradle builds still succeed and the app gracefully falls back to Local-Only mode:

```powershell
# Windows PowerShell
cd modules\tunnel-go
go test ./...
.\build-so.ps1 -Abis arm64-v8a   # single ABI (fast/slim local dev)
.\build-so.ps1                   # both arm64-v8a and x86_64
```

```bash
# Linux / macOS
cd modules/tunnel-go
go test ./...
./build-so.sh arm64-v8a          # single ABI
./build-so.sh                    # both arm64-v8a and x86_64
```

Outputs (gitignored):
- `artifacts/native/jniLibs/arm64-v8a/libtsnet_tunnel.so`
- `artifacts/native/jniLibs/x86_64/libtsnet_tunnel.so`

### Optional Bundled `cloudflared` (`direct` Flavor Only)

Runtime binary downloads are forbidden. To enable Cloudflare Named / Quick Tunnels on `direct` builds, place a build-time ARM64 `cloudflared` binary at:
- `artifacts/native/directJniLibs/arm64-v8a/libcloudflared.so`

Because `modules/app/build.gradle.kts` sets `useLegacyPackaging = true` for the `direct` flavor (injecting `android:extractNativeLibs="true"`), Android unpacks it into `applicationInfo.nativeLibraryDir` where `CloudflareTunnelProvider` checks execute permission before launching.

---

## On-Device Storage & Configuration Files

All configuration lives inside Android app-private storage (`android:allowBackup="false"`):

| Store / Path | Backing Mechanism | Contents |
|---|---|---|
| `ricogate_settings_prefs` | Jetpack DataStore (`SettingsStore`) | Non-secret preferences: `theme_id`, `tunnel_mode`, `read_only_mode`, `secret_guard_enabled`, `standby_timeout_minutes` (default `30`), `workspace_mode` (`sandbox`/`saf`/`direct`), `saf_tree_uri`, `direct_path`. |
| `ricogate_vault_prefs` | DataStore + Android Keystore + Tink `AES256_GCM` (`KeyStoreVault`) | Encrypted secrets: per-workspace bearer token (`ws_token_default`), serialized OAuth clients & SHA-256 token hashes (`oauth_manager_state_v1`), BYO Cloudflare Named Tunnel token (`cloudflare_named_token`). |
| `ricogate_tink_keyset_prefs` | `AndroidKeysetManager` SharedPreferences | Hardware-backed Tink AEAD keyset wrapped by `android-keystore://ricogate_master_key`. |
| `<filesDir>/workspaces/default` | App-private filesystem | Default sandbox workspace or SAF mirrored text cache (up to 500 files, 2 MB per file, excluding `.git`, `node_modules`, `build`, and Secret Guard matches). |
| `<filesDir>/tunnel-state` | App-private filesystem | Persistent Tailscale `tsnet` state directory so your `*.ts.net` identity persists across restarts. |

---

## Network & Port Defaults

- **Local bind address:** `127.0.0.1:2107` (`McpForegroundService.DEFAULT_PORT = 2107`), matching desktop Ricogate MCP.
- **Default workspace route:** `/w/ws_default/mcp` (legacy `/mcp` also supported for the default workspace).
- **Android DNS fallback (`tunnel-go/tunnel.go`):** When `/etc/resolv.conf` is absent on Android, `net.DefaultResolver` automatically falls back to `1.1.1.1:53` / `8.8.8.8:53` so Tailscale control-plane lookups succeed.
