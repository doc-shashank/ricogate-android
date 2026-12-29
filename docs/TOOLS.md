# Ricogate MCP Android — Tools Reference (14 Tools Across 5 Categories)

`tools/list` is **policy-aware** and **storage-aware**: it dynamically hides write tools (`write_files`, `edit_files`, `delete_file`, `move_file`, `batch`) when **Read-Only Mode** is enabled or the OAuth token only has `mcp:read`, and automatically hides `git` on SAF-only workspaces (`supportsNativeGit = false`). Arbitrary shell execution is intentionally omitted on Android.

> Adding or modifying a tool? See the [Tool Authoring Guide](TOOL_AUTHORING.md).

| Category | Tools |
|---|---|
| **File Read (6)** | `read_files` *(single `path` with optional `start_line`/`end_line`, batch `paths`, or `ranges` slices; `N\|line` format + unique short-name addressing)*, `file_outline` *(extracts classes, interfaces, functions, headings with 1-based line numbers + optional `query` filter)*, `list_directory` *(compact folder tree `depth` 1–4 or single-file size)*, `search_files` *(text or `regex`, `case_insensitive`, `file_pattern` glob, `files_only`; respects `.gitignore` & Secret Guard)*, `find_files` *(filename glob `*`/`?` or case-insensitive substring, `limit` 1–500 default 200)*, `project_summary` *(detected manifests + 2-level directory tree for optional `path`)* |
| **File Write (4)** | `write_files` *(atomic single/multi-file create or `overwrite: true`, auto-creates parent dirs, rollback on I/O failure, Undo snapshot)*, `edit_files` *(2-pass atomic single/multi-file search/replace with optional top-level `path` and `replace_all`, CRLF/BOM preservation, Undo snapshot)*, `delete_file` *(single file deletion, rejects directories and workspace roots, reversible via Undo)*, `move_file` *(move/rename file or directory, rejects moving a root or directory into itself, scans directories for secrets & `.git` internals)* |
| **Git (1)** | `git` *(pure-Java Eclipse JGit read-only inspection: `action` = `status`, `diff` with optional `staged`, `log` with optional `limit` 1–100 default 20, `branches`; optional `repo_path`; available on `direct` native-FS workspaces only)* |
| **Web (1)** | `fetch_url` *(SSRF-hardened `https://`-only fetcher with HTML-to-Markdown readable extraction, `raw`, `max_chars` 500–100000 default 25000, `offset` pagination)* |
| **Workflow (2)** | `batch_read` *(concurrent read-only tool execution in one turn, 60 KB output budget; rejects write/nested batch calls)*, `batch` *(sequential mixed read/write execution with `stop_on_error` default `true`, single unified Undo snapshot & batched SAF write-back, 60 KB output budget; rejects nested batch calls)* |

## MCP Annotations

- **Read-only tools** (`read_files`, `file_outline`, `list_directory`, `search_files`, `find_files`, `project_summary`, `git`, `fetch_url`, `batch_read`): `{ readOnlyHint: true, destructiveHint: false, idempotentHint: true }`
- **Reversible in-place edits** (`edit_files`): `{ readOnlyHint: false, destructiveHint: false, idempotentHint: false }`
- **Destructive / mutating tools** (`write_files`, `delete_file`, `move_file`, `batch`): `{ readOnlyHint: false, destructiveHint: true, idempotentHint: false }`

## Key Capabilities

- **2-pass atomic `edit_files` (`EditEngine`):** Pass 1 validates every path and applies all edits strictly in memory (preserving UTF-8 BOM and majority CRLF line endings). On failure, zero files are modified and errors include either the closest region on disk (`EDIT_NOT_FOUND`) or up to 5 contextual match snippets (`EDIT_AMBIGUOUS`). Pass 2 writes atomically via temp-file rename (with Android FUSE / sdcardfs fallback) and rolls back written files on mid-write I/O errors.
- **Unique-filename short addressing:** Unique workspace filenames (or minimal disambiguating path suffixes like `ui/Main.kt`) can be passed directly to `read_files`, `file_outline`, and `edit_files`. Ambiguous names throw `AMBIGUOUS_PATH` listing candidate paths. Creation and move destinations (`write_files`, `move_file`) always require explicit paths.
- **Pure-Java JGit inspection (`direct` flavor):** Runs directly in-process via Eclipse JGit without spawning a `git` binary. Enclosing repository discovery is strictly clamped to the workspace jail root, and `status`/`diff` omit any paths blocked by Secret Guard.
- **SSRF-hardened `fetch_url`:** Enforces `https://` only, rejects embedded credentials, resolves DNS and blocks private/loopback/link-local/CGNAT/Tailscale/multicast/IPv6-mapped/NAT64 addresses, pins the validated IP with explicit TLS SNI and HTTPS hostname verification (`PinnedIpSslSocketFactory`), validates up to 5 redirect hops, caps downloads at 500 KB, and converts HTML (`<main>`/`<article>`, headings, fenced `<pre><code>`, links, inline code) into clean Markdown.
- **Conflict-checked Undo & SAF write-back:** Every mutating tool records a snapshot in `SnapshotStore` (30 entries / 20 MB cap) with SHA-256 post-edit checksums so 1-Tap Undo refuses to clobber files edited externally (`CONFLICT`). On SAF workspaces, mutations and Undo reverts trigger `WorkspaceFs.onFilesMutated` to sync changes back to the user's SAF document tree.
- **Output redaction & UTF-16 safety:** All outputs (including errors) pass through `OutputBudget.redactAndBudget`, replacing configured secrets with `[REDACTED]`, rewriting host paths to relative/alias paths (`.` / `@alias`), and applying head/tail budgeting without splitting UTF-16 surrogate pairs.
