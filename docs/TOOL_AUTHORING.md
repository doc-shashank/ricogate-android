# Ricogate MCP Android — Tool Authoring Guide

Standard reference for **humans and LLM agents** adding or modifying tools in `ricogate-android`.

---

## 1. Where Tools Live

- **Tool registry, descriptors & handlers**: `core/src/main/kotlin/com/ricogate/mcp/tools/ToolRegistry.kt` (`AndroidToolRegistry`)
- **2-pass atomic edit engine**: `core/src/main/kotlin/com/ricogate/mcp/tools/EditEngine.kt`
- **Undo snapshot store**: `core/src/main/kotlin/com/ricogate/mcp/tools/SnapshotStore.kt`
- **Security & output guardrails**: `core/src/main/kotlin/com/ricogate/mcp/security/` (`PathGuard.kt`, `SecretGuard.kt`, `NetworkGuard.kt`, `OutputBudget.kt`, `CodedError.kt`)
- **UI category mapping**: `app/src/main/java/com/ricogate/mcp/service/McpForegroundService.kt` (`inferCategory`)

`:core` is a **pure JVM Kotlin module** — never import Android framework classes inside `:core`.

---

## 2. Anatomy of a Tool Descriptor

Every tool in `AndroidToolRegistry.ALL_DESCRIPTORS` must define:

```kotlin
ToolDescriptor(
    name = "my_tool",                               // snake_case, unique, listed in ORDERED_ANDROID_TOOL_NAMES
    description = "Clear 1-2 sentence description for LLM agents (defaults, caps, when to use).",
    category = ToolCategory.FILE_READ,              // FILE_READ | FILE_WRITE | GIT | WEB | WORKFLOW
    annotations = ToolAnnotations(
        readOnlyHint = true,                        // Drives Read-Only mode & mcp:read visibility
        destructiveHint = false,                    // True for destructive or broad mutations
        idempotentHint = true
    ),
    inputSchema = objSchema(
        buildJsonObject {
            put("path", strProp("Relative file path (or @alias/path)."))
        },
        required = listOf("path")
    )
)
```

### Design Rules for Schemas & Visibility

- Every JSON Schema property must include a clear, non-empty `description`.
- Keep read-only tools strictly separated from mutating tools: `toolList(authCtx)` automatically hides any descriptor with `readOnlyHint = false` when `readOnlyProvider()` is `true`, `pathGuard.isWorkspaceReadOnly()` is `true`, or `McpScopes.scopeAllowsWrite(authCtx.scopes)` is `false`.
- Tools that require native filesystem access (like `git`) must also be gated on `workspaceFs.supportsNativeGit` inside `toolList(authCtx)` and fail closed with `CodedError("UNSUPPORTED", ...)` if invoked directly.
- Never add arbitrary shell execution or runtime binary download tools.

---

## 3. Security & Runtime Invariants

1. **All paths go through `pathGuard`**:
   - Reads: `pathGuard.resolve(rawPath, requireWrite = false)` (or `resolveReadableFile(rawPath)` when supporting unique short-name addressing).
   - Writes: `pathGuard.resolve(rawPath, requireWrite = true)` — automatically enforces workspace & per-root Read-Only, Folder Jail, symlink resolution, `.git` protection, and Secret Guard.
   - Check `pathGuard.isWorkspaceRoot(target.absolutePath)` before any delete or move operation.
   - For directory moves, call `pathGuard.assertDirHasNoSensitiveFiles(...)` and `pathGuard.assertDirHasNoGitInternal(...)`.
2. **Atomic disk writes**:
   - Use `EditEngine.atomicWriteBytes(path, bytes)` so writes stage into a temp file and handle Android FUSE / sdcardfs `ATOMIC_MOVE` fallbacks cleanly.
   - Multi-file mutations must validate all inputs in Pass 1 before writing anything in Pass 2, and roll back partial writes on I/O failure.
3. **Undo snapshots & `batch` composability**:
   - Accept `batchAcc: BatchSnapshotAccumulator?` in every mutating handler.
   - When `batchAcc != null`, record pre-captured original bytes into `batchAcc` and call `batchAcc.markMutated(rel)` / `batchAcc.markDeleted(rel)` instead of recording a standalone snapshot or triggering `workspaceFs.onFilesMutated(...)` immediately.
   - When `batchAcc == null`, call `workspaceFs.onFilesMutated(...)` (so SAF workspaces write back immediately) and record a snapshot via `snapshotStore.recordOrNull(...)`, returning `snapshotId` (and optional `oldSnippet` / `newSnippet` capped at `MAX_SNIPPET_CHARS`) in `ToolCallResult`.
4. **Centralized output redaction & budgeting**:
   - Wrap all returned text — both success and error strings — in `redact(text, maxChars = ...)` (`OutputBudget.redactAndBudget`). This strips secrets (`[REDACTED]`), rewrites host paths to `.` / `@alias`, and slices safely on UTF-16 boundaries.
5. **Network safety**:
   - Any web-fetching tool must validate URLs and redirects through `NetworkGuard.validateFetchUrlWithIps` / `resolveAndValidateRedirect` and connect via `PinnedIpSslSocketFactory` with `instanceFollowRedirects = false`.

---

## 4. Actionable Error Contract

Throw `CodedError(code, message)` for all expected failure modes. `dispatchTool` catches `CodedError` and formats it as `Error [<CODE>]: <message>` (redacted).

Common error codes:
- `VALIDATION_ERROR` — Missing or invalid argument type/range.
- `OUTSIDE_JAIL` / `INVALID_ALIAS` / `INVALID_PATH` — Path escapes jail, unknown `@alias`, null byte, or invalid target type.
- `SECRET_BLOCKED` — Blocked by Secret Guard.
- `GIT_PROTECTED` — Attempted write or directory move touching `.git` / `.gitmodules` / `.gitattributes`.
- `READ_ONLY` — Write attempted while workspace or mounted root is read-only.
- `NOT_FOUND` / `ALREADY_EXISTS` — Missing file/repo or existing target without `overwrite: true`.
- `BINARY_FILE` / `AMBIGUOUS_PATH` — Binary file read attempt or ambiguous short-name resolution.
- `EDIT_NOT_FOUND` / `EDIT_AMBIGUOUS` — `edit_files` mismatch (include closest-region or multi-match snippets from `EditEngine`).
- `CONFLICT` — Undo revert blocked because file was modified or recreated externally.
- `SSRF_BLOCKED` / `DNS_LOOKUP_FAILED` / `TOO_MANY_REDIRECTS` — `fetch_url` network guard rejection.
- `UNSUPPORTED` — Feature unavailable on current storage backend (e.g., `git` on SAF).

---

## 5. Full Registration & Parity Checklist

When adding, renaming, or removing a tool, update **all** of the following:

- [ ] **`ORDERED_ANDROID_TOOL_NAMES`** and **`ALL_DESCRIPTORS`** in `core/src/main/kotlin/com/ricogate/mcp/tools/ToolRegistry.kt`
- [ ] **Dispatch handler** in `AndroidToolRegistry.dispatchTool(...)` (including `batchAcc` support if mutating)
- [ ] **Visibility gating** in `AndroidToolRegistry.toolList(...)` if storage- or policy-gated
- [ ] **UI category mapping** in `app/src/main/java/com/ricogate/mcp/service/McpForegroundService.kt` (`inferCategory`)
- [ ] **Documentation**: `docs/TOOLS.md` and `README.md` (tool count, table, and descriptions)
- [ ] **Tests**: Add JUnit 5 coverage in `core/src/test/kotlin/com/ricogate/mcp/tools/` (including Read-Only, Secret Guard, Folder Jail, and Undo/batch tests) and run:
  ```powershell
  .\gradlew.bat :core:test :app:testPlayDebugUnitTest :app:testDirectDebugUnitTest
  ```
