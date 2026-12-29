# Ricogate MCP Android (`ricogate-android`)

Android port of [Ricogate MCP](https://github.com/doc-shashank/ricogate-mcp) — a local-first Model Context Protocol (MCP) server and encrypted HTTPS tunnel built with Kotlin, Ktor CIO, and Jetpack Compose for connecting Gemini Android / Gemini Web connectors to on-device workspaces.

- **Version:** `0.0.1`
- **License:** GNU Affero General Public License v3.0 (`AGPL-3.0-only`) — see [`LICENSE`](./LICENSE) and [`NOTICE`](./NOTICE).

## Highlights

- **Streamable HTTP MCP Server + OAuth 2.1 (PKCE S256):** Runs locally on `127.0.0.1:2107` with RFC 9728 / RFC 8414 discovery, heads-up Android notification consent approval (6-character verification code), workspace-scoped tokens, CORS, and sliding-window rate limiting.
- **14 Sandboxed Tools:** `read_files`, `file_outline`, `list_directory`, `search_files`, `find_files`, `project_summary`, `write_files`, `edit_files`, `delete_file`, `move_file`, `git` (pure-Java Eclipse JGit on `direct` flavor), SSRF-hardened `fetch_url`, `batch_read`, and `batch`.
- **Two Distribution Flavors:**
  - `play`: Strictly Storage Access Framework (SAF) scoped-tree access with bidirectional write-back and zero restricted storage/battery permissions.
  - `direct`: Adds optional All Files Access (`MANAGE_EXTERNAL_STORAGE`) for direct filesystem + JGit access and build-time bundled `cloudflared` support.
- **Security & Undo:** Path jail, symlink checks, Secret Guard (live-toggleable), output secret/path redaction, atomic multi-file edits, and conflict-checked 1-tap Undo snapshots.
- **BYO-Account HTTPS Tunnels:** Tailscale `tsnet` Funnel (`:443`) compiled via standard Go `-buildmode=c-shared` + Android NDK JNI (`tunnel-go/`), plus optional Cloudflare Named/Quick Tunnel support on `direct`. Zero runtime binary downloads.

## Building

Requires JDK 21 and Android SDK (compileSdk 35 / minSdk 26).

```powershell
# Run core JVM tests
.\gradlew.bat :core:test

# Run Android unit tests (both flavors)
.\gradlew.bat :app:testPlayDebugUnitTest :app:testDirectDebugUnitTest

# Assemble debug APKs
.\gradlew.bat :app:assemblePlayDebug :app:assembleDirectDebug
```

### Rebuilding `libtsnet_tunnel.so` (Optional)

Requires Go (1.23+, 1.26+ recommended) and Android NDK r28+ (r30 LTS recommended):

```powershell
cd tunnel-go
.\build-so.ps1
```

This compiles `app/src/main/jniLibs/arm64-v8a/libtsnet_tunnel.so` and `app/src/main/jniLibs/x86_64/libtsnet_tunnel.so` with 16 KB page-size alignment.

## License & Attributions

Licensed under **AGPL-3.0-only**. Third-party open-source attributions are documented in [`NOTICE`](./NOTICE).
