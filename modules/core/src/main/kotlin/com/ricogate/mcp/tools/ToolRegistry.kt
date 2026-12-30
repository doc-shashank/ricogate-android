package com.ricogate.mcp.tools

import com.ricogate.mcp.auth.McpScopes
import com.ricogate.mcp.auth.VerifiedAuthContext
import com.ricogate.mcp.security.CodedError
import com.ricogate.mcp.security.NetworkGuard
import com.ricogate.mcp.security.OutputBudget
import com.ricogate.mcp.security.PathGuard
import com.ricogate.mcp.security.ResolvedTarget
import com.ricogate.mcp.security.SecretGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.errors.NoHeadException
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.dircache.DirCacheIterator
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.FileTreeIterator
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class ToolCategory {
    FILE_READ,
    FILE_WRITE,
    GIT,
    WEB,
    WORKFLOW
}

data class ToolAnnotations(
    val readOnlyHint: Boolean,
    val destructiveHint: Boolean,
    val idempotentHint: Boolean
)

data class ToolDescriptor(
    val name: String,
    val description: String,
    val category: ToolCategory,
    val annotations: ToolAnnotations,
    val inputSchema: JsonObject
)

data class ToolCallResult(
    val text: String,
    val isError: Boolean = false,
    val snapshotId: String? = null,
    val oldSnippet: String? = null,
    val newSnippet: String? = null
)

interface WorkspaceFs {
    val supportsNativeGit: Boolean
    val primaryRoot: Path
    fun onFilesMutated(mutatedRelPaths: List<String>, deletedRelPaths: List<String>) {}
}

class DirectWorkspaceFs(
    override val primaryRoot: Path
) : WorkspaceFs {
    override val supportsNativeGit: Boolean = true
}

class SafWorkspaceFsStub(
    override val primaryRoot: Path
) : WorkspaceFs {
    override val supportsNativeGit: Boolean = false
}

class AndroidToolRegistry(
    val pathGuard: PathGuard,
    val workspaceFs: WorkspaceFs,
    val snapshotStore: SnapshotStore = SnapshotStore(),
    val readOnlyProvider: () -> Boolean = { false },
    val urlFetcher: suspend (String) -> String = { rawUrl -> defaultHttpsFetch(rawUrl) },
    val secretsProvider: () -> List<String> = { emptyList() }
) {
    private class BatchSnapshotAccumulator {
        // Track first-seen original state per path so multi-step edits revert cleanly
        private val originals = LinkedHashMap<Path, Pair<String, ByteArray?>>()
        private val existedMap = HashMap<Path, Boolean>()
        private val finalPaths = LinkedHashSet<Path>()
        val mutatedRelPaths = LinkedHashSet<String>()
        val deletedRelPaths = LinkedHashSet<String>()

        fun captureBefore(path: Path, relPath: String) {
            if (path !in originals) {
                val existed = Files.exists(path) && !Files.isDirectory(path)
                val bytes = if (existed) Files.readAllBytes(path) else null
                originals[path] = relPath to bytes
                existedMap[path] = existed
            }
            finalPaths.add(path)
        }

        fun recordPreCaptured(path: Path, relPath: String, existedBefore: Boolean, originalBytes: ByteArray?) {
            if (path !in originals) {
                originals[path] = relPath to originalBytes
                existedMap[path] = existedBefore
            }
            finalPaths.add(path)
        }

        fun markMutated(relPath: String) {
            deletedRelPaths.remove(relPath)
            mutatedRelPaths.add(relPath)
        }

        fun markDeleted(relPath: String) {
            mutatedRelPaths.remove(relPath)
            deletedRelPaths.add(relPath)
        }

        fun toFileSnapshots(): List<FileSnapshot> = finalPaths.map { path ->
            val (relPath, prevBytes) = originals.getValue(path)
            val existedBefore = existedMap.getValue(path)
            val existsNow = Files.exists(path) && !Files.isDirectory(path)
            val afterSha = if (existsNow) {
                SnapshotStore.sha256Hex(Files.readAllBytes(path))
            } else {
                null
            }
            FileSnapshot(
                path = path,
                relPath = relPath,
                existedBefore = existedBefore,
                previousBytes = prevBytes,
                expectedAfterSha256 = afterSha,
                expectedDeleted = existedBefore && !existsNow
            )
        }
    }

    companion object {
        private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private const val MAX_SNIPPET_CHARS = 500
        private const val MAX_REDIRECT_HOPS = 5
        private const val MAX_DOWNLOAD_BYTES = 500_000

        private fun objSchema(
            properties: JsonObject,
            required: List<String> = emptyList()
        ): JsonObject = buildJsonObject {
            put("type", "object")
            put("properties", properties)
            if (required.isNotEmpty()) {
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
        }

        private fun strProp(desc: String, enumValues: List<String>? = null): JsonObject = buildJsonObject {
            put("type", "string")
            put("description", desc)
            if (enumValues != null) {
                put("enum", buildJsonArray { enumValues.forEach { add(JsonPrimitive(it)) } })
            }
        }

        private fun intProp(desc: String): JsonObject = buildJsonObject {
            put("type", "integer")
            put("description", desc)
        }

        private fun boolProp(desc: String): JsonObject = buildJsonObject {
            put("type", "boolean")
            put("description", desc)
        }

        private fun arrProp(desc: String, items: JsonObject): JsonObject = buildJsonObject {
            put("type", "array")
            put("description", desc)
            put("items", items)
        }

        val ORDERED_ANDROID_TOOL_NAMES: List<String> = listOf(
            "read_files",
            "file_outline",
            "list_directory",
            "search_files",
            "find_files",
            "project_summary",
            "write_files",
            "edit_files",
            "delete_file",
            "move_file",
            "git",
            "fetch_url",
            "batch_read",
            "batch"
        )

        private val ALL_DESCRIPTORS: List<ToolDescriptor> = listOf(
            ToolDescriptor(
                "read_files",
                "Read UTF-8 text files in N|line format with optional line ranges or unique short-name addressing.",
                ToolCategory.FILE_READ,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("path", strProp("Relative file path (or @alias/path) to read."))
                        put("paths", arrProp("List of relative file paths to read.", buildJsonObject { put("type", "string") }))
                        put(
                            "ranges",
                            arrProp(
                                "List of file slices with optional path, start_line, and end_line.",
                                objSchema(
                                    buildJsonObject {
                                        put("path", strProp("Relative file path (optional if top-level path is set)."))
                                        put("start_line", intProp("1-based inclusive start line."))
                                        put("end_line", intProp("1-based inclusive end line."))
                                    }
                                )
                            )
                        )
                        put("start_line", intProp("1-based inclusive start line."))
                        put("end_line", intProp("1-based inclusive end line."))
                    }
                )
            ),
            ToolDescriptor(
                "file_outline",
                "Extract structural symbols (classes, functions, methods, headings) with 1-based line numbers.",
                ToolCategory.FILE_READ,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("path", strProp("Relative path to a source or document file to outline."))
                        put("query", strProp("Optional case-insensitive substring filter for extracted symbols."))
                    },
                    required = listOf("path")
                )
            ),
            ToolDescriptor(
                "list_directory",
                "List files and folders in compact tree format (depth 1-4).",
                ToolCategory.FILE_READ,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("path", strProp("Optional relative folder or file path (defaults to workspace root '.')."))
                        put("depth", intProp("Optional recursion depth from 1 to 4 (default 1)."))
                    }
                )
            ),
            ToolDescriptor(
                "search_files",
                "Search file contents across the workspace respecting .gitignore and Secret Guard.",
                ToolCategory.FILE_READ,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("query", strProp("Text or regex pattern to search for."))
                        put("path", strProp("Optional subdirectory or @alias path to scope search."))
                        put("regex", boolProp("Treat query as a regular expression."))
                        put("case_insensitive", boolProp("Perform case-insensitive matching."))
                        put("file_pattern", strProp("Optional filename glob filter (e.g. '*.kt')."))
                        put("files_only", boolProp("Return only matching file paths and match counts."))
                    },
                    required = listOf("query")
                )
            ),
            ToolDescriptor(
                "find_files",
                "Find files by name or glob pattern across the workspace.",
                ToolCategory.FILE_READ,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("pattern", strProp("Filename glob (with * or ?) or case-insensitive substring."))
                        put("path", strProp("Optional subdirectory or @alias path to search within."))
                        put("limit", intProp("Maximum number of results (1-500, default 200)."))
                    },
                    required = listOf("pattern")
                )
            ),
            ToolDescriptor(
                "project_summary",
                "Get a one-shot overview of the workspace: manifests and 2-level directory tree.",
                ToolCategory.FILE_READ,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("path", strProp("Optional subdirectory or @alias root to summarize (defaults to '.')."))
                    }
                )
            ),
            ToolDescriptor(
                "write_files",
                "Create new text files atomically (requires overwrite: true to replace existing files).",
                ToolCategory.FILE_WRITE,
                ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
                objSchema(
                    buildJsonObject {
                        put(
                            "files",
                            arrProp(
                                "Files to create or overwrite.",
                                objSchema(
                                    buildJsonObject {
                                        put("path", strProp("Relative path (or @alias/path)."))
                                        put("content", strProp("UTF-8 text content."))
                                        put("overwrite", boolProp("Allow replacing an existing file."))
                                    },
                                    required = listOf("path", "content")
                                )
                            )
                        )
                        put("overwrite", boolProp("Default overwrite flag for all files (default false)."))
                    },
                    required = listOf("files")
                )
            ),
            ToolDescriptor(
                "edit_files",
                "Apply atomic search/replace edits across one or more files with Undo snapshot.",
                ToolCategory.FILE_WRITE,
                ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false),
                objSchema(
                    buildJsonObject {
                        put("path", strProp("Default relative file path for edits omitting path."))
                        put(
                            "edits",
                            arrProp(
                                "List of search/replace operations.",
                                objSchema(
                                    buildJsonObject {
                                        put("path", strProp("Relative file path (optional when top-level path is set)."))
                                        put("old_text", strProp("Exact text to match (include 2-3 surrounding context lines)."))
                                        put("new_text", strProp("Replacement text."))
                                        put("replace_all", boolProp("Replace all occurrences instead of requiring a unique match."))
                                    },
                                    required = listOf("old_text", "new_text")
                                )
                            )
                        )
                    },
                    required = listOf("edits")
                )
            ),
            ToolDescriptor(
                "delete_file",
                "Delete a single file inside the workspace (reversible via Undo).",
                ToolCategory.FILE_WRITE,
                ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
                objSchema(
                    buildJsonObject {
                        put("path", strProp("Relative path (or @alias/path) of the file to delete."))
                    },
                    required = listOf("path")
                )
            ),
            ToolDescriptor(
                "move_file",
                "Move or rename a file or directory inside the workspace.",
                ToolCategory.FILE_WRITE,
                ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
                objSchema(
                    buildJsonObject {
                        put("from", strProp("Relative source path (or @alias/path)."))
                        put("to", strProp("Relative destination path (or @alias/path)."))
                    },
                    required = listOf("from", "to")
                )
            ),
            ToolDescriptor(
                "git",
                "Read-only pure-Java JGit repository inspection (status, diff, log, branches).",
                ToolCategory.GIT,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("action", strProp("Git inspection action.", enumValues = listOf("status", "diff", "log", "branches")))
                        put("repo_path", strProp("Optional relative path to a repository or subdirectory (default '.')."))
                        put("staged", boolProp("Show staged diff when action is 'diff'."))
                        put("limit", intProp("Max commits for 'log' (1-100, default 20)."))
                    },
                    required = listOf("action")
                )
            ),
            ToolDescriptor(
                "fetch_url",
                "Fetch a public https:// URL with SSRF protection and readable text extraction.",
                ToolCategory.WEB,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put("url", strProp("Public https:// URL to fetch."))
                        put("raw", boolProp("Return raw response body instead of Markdown extraction."))
                        put("max_chars", intProp("Maximum characters to return (500-100000, default 25000)."))
                        put("offset", intProp("Character offset into the extracted document for pagination (default 0)."))
                    },
                    required = listOf("url")
                )
            ),
            ToolDescriptor(
                "batch_read",
                "Run multiple read-only tools concurrently in one turn.",
                ToolCategory.WORKFLOW,
                ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
                objSchema(
                    buildJsonObject {
                        put(
                            "calls",
                            arrProp(
                                "Read-only tool calls to run concurrently.",
                                objSchema(
                                    buildJsonObject {
                                        put("tool", strProp("Read-only tool name."))
                                        put("arguments", buildJsonObject { put("type", "object"); put("description", "Tool arguments.") })
                                    },
                                    required = listOf("tool")
                                )
                            )
                        )
                    },
                    required = listOf("calls")
                )
            ),
            ToolDescriptor(
                "batch",
                "Run mixed read/write tool calls with sequential write barriers and unified Undo.",
                ToolCategory.WORKFLOW,
                ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
                objSchema(
                    buildJsonObject {
                        put(
                            "calls",
                            arrProp(
                                "Tool calls to execute sequentially.",
                                objSchema(
                                    buildJsonObject {
                                        put("tool", strProp("Tool name."))
                                        put("arguments", buildJsonObject { put("type", "object"); put("description", "Tool arguments.") })
                                    },
                                    required = listOf("tool")
                                )
                            )
                        )
                        put("stop_on_error", boolProp("Stop executing remaining calls after the first error (default true)."))
                    },
                    required = listOf("calls")
                )
            )
        )

        private val DEFAULT_SKIP_DIRS = setOf(".git", "node_modules", ".gradle", "build", "dist", ".idea", "__pycache__")

        private val OUTLINE_PATTERNS = listOf(
            Regex("""^\s*(?:public|private|protected|internal|open|abstract|final|sealed|data|value|enum|annotation|static|\s)*(?:class|interface|object|struct|trait|enum|record)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
            Regex("""^\s*(?:public|private|protected|internal|override|suspend|inline|operator|infix|tailrec|static|async|\s)*(?:fun|function|def|fn)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
            Regex("""^\s*(?:export\s+)?(?:default\s+)?(?:async\s+)?(?:const|let|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:async\s+)?\("""),
            Regex("""^(#{1,6})\s+(.+)$""")
        )

        private val HTML_COMMENT_RE = Regex("<!--[\\s\\S]*?-->")
        private val HTML_NOISE_TAGS_RE = Regex("(?is)<(script|style|svg|noscript|template)\\b[^>]*>[\\s\\S]*?</\\1>")
        private val HTML_CHROME_TAGS_RE = Regex("(?is)<(nav|footer|aside|header|form)\\b[^>]*>[\\s\\S]*?</\\1>")
        private val HTML_MAIN_RE = Regex("(?is)<main\\b[^>]*>([\\s\\S]*?)</main>")
        private val HTML_ARTICLE_RE = Regex("(?is)<article\\b[^>]*>([\\s\\S]*?)</article>")
        private val HTML_PRE_RE = Regex("(?is)<pre\\b[^>]*>([\\s\\S]*?)</pre>")
        private val HTML_CODE_TAG_RE = Regex("(?i)<code\\b([^>]*)>")
        private val HTML_LANG_RE = Regex("(?i)\\b(?:language|lang)-([a-z0-9_+#.-]+)")
        private val HTML_HEADING_RE = Regex("(?is)<h([1-6])\\b[^>]*>([\\s\\S]*?)</h\\1>")
        private val HTML_ANCHOR_RE = Regex("(?is)<a\\b([^>]*)>([\\s\\S]*?)</a>")
        private val HTML_HREF_RE = Regex("(?i)\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
        private val HTML_INLINE_CODE_RE = Regex("(?is)<code\\b[^>]*>([\\s\\S]*?)</code>")
        private val HTML_BR_RE = Regex("(?i)<br\\s*/?>")
        private val HTML_LI_RE = Regex("(?i)<li\\b[^>]*>")
        private val HTML_BLOCK_CLOSE_RE = Regex("(?i)</(p|div|li|tr|h[1-6]|section|article|header|footer|nav|main|aside|blockquote|pre|dt|dd|table)>")
        private val HTML_BLOCK_OPEN_RE = Regex("(?i)<(p|div|tr)\\b[^>]*>")
        private val HTML_TAG_RE = Regex("<[^>]+>")
        private val HTML_ENTITY_RE = Regex("(?i)&(#x[0-9a-f]+|#\\d+|[a-z]+);")
        private val PRE_TOKEN_RE = Regex("^\uE000PRE_(\\d+)\uE001$")

        private val NAMED_ENTITIES = mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'",
            "nbsp" to " ",
            "ndash" to "â€“",
            "mdash" to "â€”",
            "copy" to "Â©"
        )

        internal fun decodeHtmlEntities(str: String): String = HTML_ENTITY_RE.replace(str) { m ->
            val code = m.groupValues[1].lowercase()
            NAMED_ENTITIES[code]?.let { return@replace it }
            if (code.startsWith("#x")) {
                val n = code.substring(2).toIntOrNull(16)
                if (n != null && n > 0 && n <= 0x10FFFF && n !in 0xD800..0xDFFF) {
                    return@replace String(Character.toChars(n))
                }
            } else if (code.startsWith("#")) {
                val n = code.substring(1).toIntOrNull(10)
                if (n != null && n > 0 && n <= 0x10FFFF && n !in 0xD800..0xDFFF) {
                    return@replace String(Character.toChars(n))
                }
            }
            m.value
        }

        internal fun htmlToReadableText(html: String, baseUrl: String = ""): String {
            var s = HTML_COMMENT_RE.replace(html, " ")
            s = HTML_NOISE_TAGS_RE.replace(s, "\n")

            fun convertFragment(frag: String): String {
                var f = frag
                val preBlocks = ArrayList<String>()
                f = HTML_PRE_RE.replace(f) { m ->
                    val inner = m.groupValues[1]
                    var lang = ""
                    val codeTag = HTML_CODE_TAG_RE.find(inner)
                    if (codeTag != null) {
                        val lm = HTML_LANG_RE.find(codeTag.groupValues[1])
                        if (lm != null) lang = lm.groupValues[1].lowercase()
                    }
                    var code = HTML_BR_RE.replace(inner, "\n")
                    code = HTML_TAG_RE.replace(code, "")
                    code = decodeHtmlEntities(code).replace("\r\n", "\n")
                    val codeLines = code.split('\n').toMutableList()
                    while (codeLines.isNotEmpty() && codeLines.first().isBlank()) codeLines.removeAt(0)
                    while (codeLines.isNotEmpty() && codeLines.last().isBlank()) codeLines.removeAt(codeLines.lastIndex)
                    val fence = if (codeLines.any { "```" in it }) "~~~~" else "```"
                    val token = "\uE000PRE_${preBlocks.size}\uE001"
                    preBlocks.add("$fence$lang\n${codeLines.joinToString("\n")}\n$fence")
                    "\n\n$token\n\n"
                }

                f = HTML_HEADING_RE.replace(f) { m ->
                    val level = m.groupValues[1].toInt().coerceIn(1, 6)
                    val clean = decodeHtmlEntities(HTML_TAG_RE.replace(m.groupValues[2], " "))
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    if (clean.isEmpty()) "\n" else "\n\n${"#".repeat(level)} $clean\n\n"
                }

                f = HTML_ANCHOR_RE.replace(f) { m ->
                    val attrs = m.groupValues[1]
                    val text = decodeHtmlEntities(HTML_TAG_RE.replace(m.groupValues[2], " "))
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val hm = HTML_HREF_RE.find(attrs)
                    val rawHref = if (hm != null) {
                        val raw = hm.groupValues[1].ifEmpty { hm.groupValues[2].ifEmpty { hm.groupValues[3] } }
                        decodeHtmlEntities(raw).trim()
                    } else ""
                    if (rawHref.isEmpty() || rawHref.startsWith("#") ||
                        rawHref.startsWith("javascript:", ignoreCase = true) ||
                        rawHref.startsWith("data:", ignoreCase = true) ||
                        rawHref.startsWith("vbscript:", ignoreCase = true)
                    ) {
                        text
                    } else {
                        val resolvedHref = if (baseUrl.isNotEmpty()) {
                            try { URI(baseUrl).resolve(rawHref).toString() } catch (_: Exception) { rawHref }
                        } else rawHref
                        when {
                            text.isEmpty() -> resolvedHref
                            text == resolvedHref -> text
                            else -> "[$text]($resolvedHref)"
                        }
                    }
                }

                f = HTML_INLINE_CODE_RE.replace(f) { m ->
                    val clean = decodeHtmlEntities(HTML_TAG_RE.replace(m.groupValues[1], ""))
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    when {
                        clean.isEmpty() -> ""
                        '`' in clean -> "`` $clean ``"
                        else -> "`$clean`"
                    }
                }

                f = HTML_BR_RE.replace(f, "\n")
                f = HTML_LI_RE.replace(f, "\n- ")
                f = HTML_BLOCK_CLOSE_RE.replace(f, "\n")
                f = HTML_BLOCK_OPEN_RE.replace(f, "\n")
                f = HTML_TAG_RE.replace(f, "")
                f = decodeHtmlEntities(f)

                val lines = f.split(Regex("\\r?\\n"))
                val out = ArrayList<String>(lines.size)
                var blankRun = 0
                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    val preMatch = PRE_TOKEN_RE.matchEntire(trimmed)
                    if (preMatch != null) {
                        blankRun = 0
                        out.add(preBlocks[preMatch.groupValues[1].toInt()])
                        continue
                    }
                    val cleanLine = rawLine.replace(Regex("[ \\t]+"), " ").trim()
                    if (cleanLine.isEmpty()) {
                        blankRun++
                        if (blankRun <= 2) out.add("")
                    } else {
                        blankRun = 0
                        out.add(cleanLine)
                    }
                }
                return out.joinToString("\n").trim()
            }

            val stripped = HTML_CHROME_TAGS_RE.replace(s, "\n")
            val fullClean = convertFragment(stripped)
            val mainMatch = HTML_MAIN_RE.find(stripped) ?: HTML_ARTICLE_RE.find(stripped)
            if (mainMatch != null) {
                val mainClean = convertFragment(mainMatch.groupValues[1])
                if (mainClean.length >= 300 && mainClean.length >= fullClean.length / 4) {
                    return mainClean
                }
            }
            return fullClean
        }

        private class PinnedIpSslSocketFactory(
            private val delegate: SSLSocketFactory,
            private val pinnedIp: String,
            private val sniHost: String,
            private val connectTimeoutMs: Int
        ) : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

            private fun configureSni(socket: Socket): Socket {
                if (socket is SSLSocket && !NetworkGuard.isLiteralIp(sniHost)) {
                    val params = socket.sslParameters
                    params.serverNames = listOf(SNIHostName(sniHost))
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    socket.sslParameters = params
                }
                return socket
            }

            private fun connectPinned(port: Int): Socket {
                val raw = Socket()
                raw.connect(InetSocketAddress(InetAddress.getByName(pinnedIp), port), connectTimeoutMs)
                return configureSni(delegate.createSocket(raw, sniHost, port, true))
            }

            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
                configureSni(delegate.createSocket(s, sniHost, port, autoClose))

            override fun createSocket(host: String?, port: Int): Socket = connectPinned(port)
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                connectPinned(port)
            override fun createSocket(host: InetAddress?, port: Int): Socket = connectPinned(port)
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                connectPinned(port)
        }

        internal suspend fun defaultHttpsFetch(
            rawUrl: String,
            maxDownloadBytes: Int = MAX_DOWNLOAD_BYTES
        ): String = withContext(Dispatchers.IO) {
            var currentUrl = rawUrl
            var hops = 0
            while (true) {
                val (uri, ips) = NetworkGuard.validateFetchUrlWithIps(currentUrl) { host ->
                    InetAddress.getAllByName(host).mapNotNull { it.hostAddress }
                }
                val pinnedIp = ips.first()
                val host = uri.host
                val conn = URL(uri.toString()).openConnection() as HttpsURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.sslSocketFactory = PinnedIpSslSocketFactory(
                    delegate = SSLSocketFactory.getDefault() as SSLSocketFactory,
                    pinnedIp = pinnedIp,
                    sniHost = host,
                    connectTimeoutMs = 10_000
                )
                conn.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                conn.setRequestProperty("User-Agent", "Ricogate-MCP-Android/0.0.33")
                try {
                    val code = conn.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        if (++hops > MAX_REDIRECT_HOPS) {
                            throw CodedError("TOO_MANY_REDIRECTS", "Exceeded maximum redirect hops ($MAX_REDIRECT_HOPS)")
                        }
                        val location = conn.getHeaderField("Location").orEmpty()
                        val nextUri = NetworkGuard.resolveAndValidateRedirect(uri, location) { h ->
                            InetAddress.getAllByName(h).mapNotNull { it.hostAddress }
                        }
                        currentUrl = nextUri.toString()
                        continue
                    }
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    if (stream == null) return@withContext ""
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var remaining = maxDownloadBytes
                        while (remaining > 0) {
                            val n = input.read(buf, 0, minOf(buf.size, remaining))
                            if (n < 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                        return@withContext out.toString(StandardCharsets.UTF_8.name())
                    }
                } finally {
                    conn.disconnect()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            ""
        }
    }

    private fun redact(text: String, maxChars: Int = 20_000): String = OutputBudget.redactAndBudget(
        text = text,
        secrets = secretsProvider(),
        primaryRoot = pathGuard.primaryRootPath(),
        extraRoots = pathGuard.mountedExtraRoots().associate { it.alias to it.path },
        maxChars = maxChars
    )

    private fun canWrite(authCtx: VerifiedAuthContext): Boolean =
        McpScopes.scopeAllowsWrite(authCtx.scopes) && !readOnlyProvider() && !pathGuard.isWorkspaceReadOnly()

    fun toolList(authCtx: VerifiedAuthContext): List<ToolDescriptor> {
        if (!McpScopes.scopeAllowsRead(authCtx.scopes)) return emptyList()
        val writable = canWrite(authCtx)
        return ALL_DESCRIPTORS.filter { desc ->
            when {
                desc.name == "git" && !workspaceFs.supportsNativeGit -> false
                !desc.annotations.readOnlyHint && !writable -> false
                else -> true
            }
        }
    }

    suspend fun callTool(
        name: String,
        arguments: JsonObject,
        authCtx: VerifiedAuthContext
    ): ToolCallResult = dispatchTool(name, arguments, authCtx, batchAcc = null)

    private suspend fun dispatchTool(
        name: String,
        arguments: JsonObject,
        authCtx: VerifiedAuthContext,
        batchAcc: BatchSnapshotAccumulator?
    ): ToolCallResult = withContext(Dispatchers.IO) {
        val allowedNames = toolList(authCtx).mapTo(HashSet()) { it.name }
        if (name !in allowedNames) {
            return@withContext ToolCallResult(
                redact("Error: Tool \"$name\" is not available in this workspace or scope."),
                isError = true
            )
        }
        try {
            when (name) {
                "read_files" -> handleReadFiles(arguments)
                "file_outline" -> handleFileOutline(arguments)
                "list_directory" -> handleListDirectory(arguments)
                "search_files" -> handleSearchFiles(arguments)
                "find_files" -> handleFindFiles(arguments)
                "project_summary" -> handleProjectSummary(arguments)
                "write_files" -> handleWriteFiles(arguments, batchAcc)
                "edit_files" -> handleEditFiles(arguments, batchAcc)
                "delete_file" -> handleDeleteFile(arguments, batchAcc)
                "move_file" -> handleMoveFile(arguments, batchAcc)
                "git" -> handleGit(arguments)
                "fetch_url" -> handleFetchUrl(arguments)
                "batch_read" -> handleBatchRead(arguments, authCtx)
                "batch" -> handleBatch(arguments, authCtx)
                else -> ToolCallResult(redact("Error: Unknown tool \"$name\""), isError = true)
            }
        } catch (e: CodedError) {
            ToolCallResult(redact("Error [${e.code}]: ${e.message}"), isError = true)
        } catch (e: Exception) {
            ToolCallResult(redact("Error: ${e.message ?: e::class.simpleName}"), isError = true)
        }
    }

    // -------------------------------------------------------------------------
    // Gitignore & workspace file walking helpers
    // -------------------------------------------------------------------------

    private data class IgnoreRule(
        val regex: Regex,
        val dirOnly: Boolean,
        val anchored: Boolean,
        val negated: Boolean
    )

    private fun loadGitignoreRules(root: Path): List<IgnoreRule> {
        val gi = root.resolve(".gitignore")
        if (!Files.exists(gi) || Files.isDirectory(gi)) return emptyList()
        val lines = try {
            Files.readAllLines(gi, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            return emptyList()
        }
        val rules = ArrayList<IgnoreRule>()
        for (raw in lines) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val negated = trimmed.startsWith("!")
            val withoutBang = if (negated) trimmed.substring(1).trim() else trimmed
            if (withoutBang.isEmpty()) continue
            val dirOnly = withoutBang.endsWith("/")
            val body = withoutBang.removePrefix("/").removeSuffix("/")
            if (body.isEmpty()) continue
            val anchored = withoutBang.startsWith("/") || '/' in body
            rules.add(IgnoreRule(globToRegex(body), dirOnly, anchored, negated))
        }
        return rules
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            if (glob.startsWith("/**/", i)) {
                sb.append("/(?:.*/)?")
                i += 4
                continue
            }
            if (glob.startsWith("**/", i)) {
                sb.append("(?:.*/)?")
                i += 3
                continue
            }
            if (glob.startsWith("/**", i) && i + 3 == glob.length) {
                sb.append("(?:/.*)?")
                i += 3
                continue
            }
            when (val ch = glob[i]) {
                '*' -> {
                    if (i + 1 < glob.length && glob[i + 1] == '*') {
                        sb.append(".*")
                        i++
                    } else {
                        sb.append("[^/]*")
                    }
                }
                '?' -> sb.append("[^/]")
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> {
                    sb.append('\\').append(ch)
                }
                else -> sb.append(ch)
            }
            i++
        }
        sb.append("$")
        return Regex(sb.toString())
    }

    private fun isIgnored(relPosix: String, isDir: Boolean, rules: List<IgnoreRule>): Boolean {
        val segs = relPosix.split('/').filter { it.isNotEmpty() }
        if (segs.any { it in DEFAULT_SKIP_DIRS }) return true
        if (pathGuard.isSecretGuardEnabled() && SecretGuard.isSensitiveRelPath(relPosix)) return true
        val base = segs.lastOrNull() ?: return false
        var ignored = false
        for (r in rules) {
            if (r.dirOnly && !isDir) continue
            val matched = if (r.anchored) {
                r.regex.matches(relPosix)
            } else {
                r.regex.matches(base) || r.regex.matches(relPosix)
            }
            if (matched) {
                ignored = !r.negated
            }
        }
        return ignored
    }

    private fun isSymlinkSafeWithinRoot(entry: Path, rootCanon: Path): Boolean {
        if (!Files.isSymbolicLink(entry)) return true
        val canon = try {
            PathGuard.resolveCanonicalPath(entry)
        } catch (_: Exception) {
            return false
        }
        if (pathGuard.isOutsideJailRoot(rootCanon, canon)) return false
        if (pathGuard.isSecretGuardEnabled()) {
            val relCanon = try {
                rootCanon.relativize(canon).toString().replace('\\', '/')
            } catch (_: Exception) {
                canon.fileName?.toString().orEmpty()
            }
            if (SecretGuard.isSensitiveRelPath(relCanon)) return false
        }
        return true
    }

    private fun walkVisibleFiles(
        baseDir: Path,
        root: Path,
        rules: List<IgnoreRule>,
        rootAlias: String? = null,
        maxFiles: Int = 5000
    ): List<Pair<Path, String>> {
        val out = ArrayList<Pair<Path, String>>()
        if (!Files.exists(baseDir)) return out
        val rootCanon = PathGuard.resolveCanonicalPath(root)
        Files.walkFileTree(baseDir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == baseDir) return FileVisitResult.CONTINUE
                if (!isSymlinkSafeWithinRoot(dir, rootCanon)) return FileVisitResult.SKIP_SUBTREE
                val rel = root.relativize(dir).toString().replace('\\', '/')
                if (isIgnored(rel, isDir = true, rules = rules)) return FileVisitResult.SKIP_SUBTREE
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!isSymlinkSafeWithinRoot(file, rootCanon)) return FileVisitResult.CONTINUE
                val rel = root.relativize(file).toString().replace('\\', '/')
                if (!isIgnored(rel, isDir = false, rules = rules)) {
                    val displayRel = if (rootAlias != null) "@$rootAlias/$rel" else rel
                    out.add(file to displayRel)
                    if (out.size >= maxFiles) return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }
        })
        return out
    }

    /**
     * Resolves a path with fallback to unique short-name addressing (e.g. "Calculator.kt" -> "src/Calculator.kt").
     */
    private fun resolveReadableFile(rawPath: String): ResolvedTarget {
        val direct = pathGuard.resolve(rawPath, requireWrite = false)
        if (Files.exists(direct.absolutePath) && !Files.isDirectory(direct.absolutePath)) {
            return direct
        }
        if (rawPath.startsWith("@") || ".." in rawPath) return direct

        val normQuery = rawPath.replace('\\', '/').trimStart('/')
        val root = PathGuard.resolveCanonicalPath(pathGuard.primaryRootPath())
        val rules = loadGitignoreRules(root)
        val matches = walkVisibleFiles(root, root, rules).filter { (_, rel) ->
            rel == normQuery || rel.endsWith("/$normQuery")
        }
        if (matches.size == 1) {
            return pathGuard.resolve(matches[0].second, requireWrite = false)
        }
        if (matches.size > 1) {
            val choices = matches.take(5).joinToString(", ") { it.second }
            throw CodedError("AMBIGUOUS_PATH", "Multiple files match \"$rawPath\": $choices")
        }
        return direct
    }

    private fun formatBytesShort(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun strArg(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun intArg(obj: JsonObject, key: String): Int? =
        (obj[key] as? JsonPrimitive)?.intOrNull

    private fun boolArg(obj: JsonObject, key: String): Boolean? =
        (obj[key] as? JsonPrimitive)?.booleanOrNull

    private fun readUtf8TextChecked(path: Path, relPath: String): String {
        val rawBytes = Files.readAllBytes(path)
        val probeLen = minOf(rawBytes.size, 8192)
        for (i in 0 until probeLen) {
            if (rawBytes[i] == 0.toByte()) {
                throw CodedError("BINARY_FILE", "Cannot read binary file as UTF-8 text: $relPath")
            }
        }
        val hasBom = rawBytes.size >= 3 &&
            rawBytes[0] == UTF8_BOM[0] &&
            rawBytes[1] == UTF8_BOM[1] &&
            rawBytes[2] == UTF8_BOM[2]
        return if (hasBom) {
            String(rawBytes, 3, rawBytes.size - 3, StandardCharsets.UTF_8)
        } else {
            String(rawBytes, StandardCharsets.UTF_8)
        }
    }

    // -------------------------------------------------------------------------
    // Read tools
    // -------------------------------------------------------------------------

    private fun readSingleSlice(rawPath: String, startLine: Int?, endLine: Int?): String {
        val target = resolveReadableFile(rawPath)
        if (!Files.exists(target.absolutePath) || Files.isDirectory(target.absolutePath)) {
            throw CodedError("NOT_FOUND", "File not found: $rawPath")
        }
        val decoded = readUtf8TextChecked(target.absolutePath, target.relPath)
        if (decoded.isEmpty()) {
            return "File: ${target.relPath} (empty file, 0 lines)"
        }
        val text = decoded.replace("\r\n", "\n")
        val lines = text.split('\n')
        val s = (startLine ?: 1).coerceIn(1, lines.size.coerceAtLeast(1))
        val e = (endLine ?: lines.size).coerceIn(s, lines.size.coerceAtLeast(1))
        val body = (s..e).joinToString("\n") { ln -> "$ln|${lines[ln - 1]}" }
        return "File: ${target.relPath} (lines $s-$e of ${lines.size})\n\n$body"
    }

    private fun handleReadFiles(args: JsonObject): ToolCallResult {
        val defaultPath = strArg(args, "path")
        val startLine = intArg(args, "start_line")
        val endLine = intArg(args, "end_line")
        val pathsArr = args["paths"] as? JsonArray
        val rangesArr = args["ranges"] as? JsonArray

        val output = when {
            rangesArr != null -> rangesArr.joinToString("\n\n") { elem ->
                val obj = elem.jsonObject
                val p = strArg(obj, "path") ?: defaultPath ?: throw CodedError("VALIDATION_ERROR", "Missing path in ranges")
                readSingleSlice(p, intArg(obj, "start_line"), intArg(obj, "end_line"))
            }
            pathsArr != null -> pathsArr.joinToString("\n\n") { elem ->
                readSingleSlice(elem.jsonPrimitive.content, startLine, endLine)
            }
            defaultPath != null -> readSingleSlice(defaultPath, startLine, endLine)
            else -> throw CodedError("VALIDATION_ERROR", "read_files requires path, paths, or ranges")
        }
        return ToolCallResult(redact(output))
    }

    private fun handleFileOutline(args: JsonObject): ToolCallResult {
        val rawPath = strArg(args, "path") ?: throw CodedError("VALIDATION_ERROR", "file_outline requires path")
        val query = strArg(args, "query")?.lowercase()
        val target = resolveReadableFile(rawPath)
        if (!Files.exists(target.absolutePath) || Files.isDirectory(target.absolutePath)) {
            throw CodedError("NOT_FOUND", "File not found: $rawPath")
        }
        val decoded = readUtf8TextChecked(target.absolutePath, target.relPath)
        val lines = if (decoded.isEmpty()) emptyList() else decoded.replace("\r\n", "\n").split('\n')
        val symbols = ArrayList<String>()
        for ((idx, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) continue
            if (OUTLINE_PATTERNS.any { it.containsMatchIn(rawLine) }) {
                val clean = trimmed.replace(Regex("\\s+"), " ").take(120)
                if (query == null || clean.lowercase().contains(query)) {
                    symbols.add("L${idx + 1}: $clean")
                }
            }
        }
        val body = if (symbols.isEmpty()) "(no symbols found)" else symbols.joinToString("\n")
        return ToolCallResult(redact("Outline: ${target.relPath} (${lines.size} lines)\n$body"))
    }

    private fun handleListDirectory(args: JsonObject): ToolCallResult {
        val rawPath = strArg(args, "path") ?: "."
        val depth = (intArg(args, "depth") ?: 1).coerceIn(1, 4)
        val target = pathGuard.resolve(rawPath, requireWrite = false)
        if (!Files.exists(target.absolutePath)) {
            throw CodedError("NOT_FOUND", "Path not found: $rawPath")
        }
        if (!Files.isDirectory(target.absolutePath)) {
            val size = Files.size(target.absolutePath)
            return ToolCallResult(redact("${target.relPath} (${formatBytesShort(size)})"))
        }
        val rules = loadGitignoreRules(target.rootPath)
        val rootCanon = PathGuard.resolveCanonicalPath(target.rootPath)
        val sb = StringBuilder()

        fun renderDir(dir: Path, curDepth: Int, indent: String) {
            val children = Files.list(dir).use { stream ->
                stream.toList().sortedWith(compareBy<Path>({ !Files.isDirectory(it) }, { it.fileName.toString().lowercase() }))
            }
            for (child in children) {
                if (!isSymlinkSafeWithinRoot(child, rootCanon)) continue
                val rel = target.rootPath.relativize(child).toString().replace('\\', '/')
                val isDir = Files.isDirectory(child)
                if (isIgnored(rel, isDir, rules)) continue
                val name = child.fileName.toString()
                if (isDir) {
                    sb.append("$indent$name/\n")
                    if (curDepth < depth) {
                        renderDir(child, curDepth + 1, "$indent  ")
                    }
                } else {
                    val size = try { Files.size(child) } catch (_: Exception) { 0L }
                    sb.append("$indent$name (${formatBytesShort(size)})\n")
                }
            }
        }

        renderDir(target.absolutePath, 1, "")
        val out = sb.toString().trimEnd().ifEmpty { "(empty directory)" }
        return ToolCallResult(redact(out))
    }

    private fun handleSearchFiles(args: JsonObject): ToolCallResult {
        val query = strArg(args, "query") ?: throw CodedError("VALIDATION_ERROR", "search_files requires query")
        val rawPath = strArg(args, "path") ?: "."
        val useRegex = boolArg(args, "regex") ?: false
        val caseInsensitive = boolArg(args, "case_insensitive") ?: false
        val filePattern = strArg(args, "file_pattern")
        val filesOnly = boolArg(args, "files_only") ?: false

        val target = pathGuard.resolve(rawPath, requireWrite = false)
        val rules = loadGitignoreRules(target.rootPath)
        val patternRegex = filePattern?.let { globToRegex(it) }

        val compiledRegex = if (useRegex) {
            if (caseInsensitive) Regex(query, RegexOption.IGNORE_CASE) else Regex(query)
        } else null
        val matcher: (String) -> Boolean = if (compiledRegex != null) {
            { line -> compiledRegex.containsMatchIn(line) }
        } else {
            { line -> line.contains(query, ignoreCase = caseInsensitive) }
        }

        val files = if (Files.isDirectory(target.absolutePath)) {
            walkVisibleFiles(target.absolutePath, target.rootPath, rules, rootAlias = target.rootAlias)
        } else {
            listOf(target.absolutePath to target.relPath)
        }

        val sb = StringBuilder()
        var totalMatches = 0
        for ((file, rel) in files) {
            if (patternRegex != null) {
                val base = file.fileName.toString()
                if (!patternRegex.matches(base) && !patternRegex.matches(rel)) continue
            }
            val bytes = try {
                if (Files.size(file) > 2L * 1024L * 1024L) continue
                Files.readAllBytes(file)
            } catch (_: Exception) {
                continue
            }
            if (bytes.any { it == 0.toByte() }) continue // skip binary
            val lines = String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").split('\n')
            val hits = ArrayList<Pair<Int, String>>()
            for ((idx, line) in lines.withIndex()) {
                if (matcher(line)) {
                    hits.add((idx + 1) to line)
                    totalMatches++
                }
            }
            if (hits.isNotEmpty()) {
                if (filesOnly) {
                    sb.append("$rel (${hits.size})\n")
                } else {
                    sb.append("=== $rel ===\n")
                    for ((ln, txt) in hits.take(50)) {
                        sb.append("$ln: $txt\n")
                    }
                }
            }
        }
        val out = if (totalMatches == 0) "No matches found." else sb.toString().trimEnd()
        return ToolCallResult(redact(out))
    }

    private fun handleFindFiles(args: JsonObject): ToolCallResult {
        val pattern = strArg(args, "pattern") ?: throw CodedError("VALIDATION_ERROR", "find_files requires pattern")
        val rawPath = strArg(args, "path") ?: "."
        val limit = (intArg(args, "limit") ?: 200).coerceIn(1, 500)
        val target = pathGuard.resolve(rawPath, requireWrite = false)
        val rules = loadGitignoreRules(target.rootPath)
        val hasWildcard = '*' in pattern || '?' in pattern
        val re = if (hasWildcard) Regex(globToRegex(pattern).pattern, RegexOption.IGNORE_CASE) else null

        val matches = walkVisibleFiles(target.absolutePath, target.rootPath, rules, rootAlias = target.rootAlias)
            .map { it.second }
            .filter { rel ->
                val base = rel.substringAfterLast('/')
                if (re != null) re.matches(base) || re.matches(rel)
                else rel.contains(pattern, ignoreCase = true)
            }
            .take(limit)

        val out = if (matches.isEmpty()) "No files found matching \"$pattern\"." else "${matches.size} match(es):\n" + matches.joinToString("\n")
        return ToolCallResult(redact(out))
    }

    private fun handleProjectSummary(args: JsonObject): ToolCallResult {
        val rawPath = strArg(args, "path") ?: "."
        val target = pathGuard.resolve(rawPath, requireWrite = false)
        val manifestNames = listOf(
            "build.gradle.kts", "build.gradle", "settings.gradle.kts", "package.json",
            "Cargo.toml", "pyproject.toml", "go.mod", "pom.xml", "README.md"
        )
        val detected = manifestNames.filter { Files.exists(target.absolutePath.resolve(it)) }
        val tree = handleListDirectory(JsonObject(mapOf("path" to JsonPrimitive(rawPath), "depth" to JsonPrimitive(2)))).text
        val sb = StringBuilder()
        sb.append("Workspace summary (${target.relPath})\n")
        if (detected.isNotEmpty()) {
            sb.append("Detected files: ${detected.joinToString(", ")}\n")
        }
        sb.append("\nTree (depth 2):\n")
        sb.append(tree)
        return ToolCallResult(redact(sb.toString()))
    }

    // -------------------------------------------------------------------------
    // Write tools
    // -------------------------------------------------------------------------

    private fun handleWriteFiles(args: JsonObject, batchAcc: BatchSnapshotAccumulator?): ToolCallResult {
        val filesArr = args["files"]?.jsonArray
            ?: throw CodedError("VALIDATION_ERROR", "write_files requires files array")
        val topOverwrite = boolArg(args, "overwrite") ?: false

        data class PlannedWrite(val target: ResolvedTarget, val bytes: ByteArray, val existed: Boolean, val prevBytes: ByteArray?)

        val planned = ArrayList<PlannedWrite>(filesArr.size)
        for (elem in filesArr) {
            val obj = elem.jsonObject
            val p = strArg(obj, "path") ?: throw CodedError("VALIDATION_ERROR", "Missing path in write_files")
            val content = strArg(obj, "content") ?: throw CodedError("VALIDATION_ERROR", "Missing content in write_files")
            val overwrite = boolArg(obj, "overwrite") ?: topOverwrite
            val resolved = pathGuard.resolve(p, requireWrite = true)
            val existed = Files.exists(resolved.absolutePath)
            if (existed && Files.isDirectory(resolved.absolutePath)) {
                throw CodedError("INVALID_PATH", "Target path is a directory: ${resolved.relPath}")
            }
            if (existed && !overwrite) {
                throw CodedError("ALREADY_EXISTS", "File already exists: ${resolved.relPath} (set overwrite: true to replace)")
            }
            val prevBytes = if (existed) Files.readAllBytes(resolved.absolutePath) else null
            planned.add(PlannedWrite(resolved, content.toByteArray(StandardCharsets.UTF_8), existed, prevBytes))
        }

        val writtenSoFar = ArrayList<PlannedWrite>(planned.size)
        val localSnaps = ArrayList<FileSnapshot>(planned.size)
        try {
            for (pw in planned) {
                EditEngine.atomicWriteBytes(pw.target.absolutePath, pw.bytes)
                writtenSoFar.add(pw)
                if (batchAcc == null) {
                    localSnaps.add(
                        FileSnapshot(
                            path = pw.target.absolutePath,
                            relPath = pw.target.relPath,
                            existedBefore = pw.existed,
                            previousBytes = pw.prevBytes,
                            expectedAfterSha256 = SnapshotStore.sha256Hex(pw.bytes)
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            for (pw in writtenSoFar.asReversed()) {
                runCatching {
                    if (pw.existed && pw.prevBytes != null) {
                        EditEngine.atomicWriteBytes(pw.target.absolutePath, pw.prevBytes)
                    } else {
                        Files.deleteIfExists(pw.target.absolutePath)
                    }
                }
            }
            throw t
        }

        if (batchAcc != null) {
            for (pw in planned) {
                batchAcc.recordPreCaptured(pw.target.absolutePath, pw.target.relPath, pw.existed, pw.prevBytes)
                batchAcc.markMutated(pw.target.relPath)
            }
        } else {
            workspaceFs.onFilesMutated(
                mutatedRelPaths = planned.map { it.target.relPath },
                deletedRelPaths = emptyList()
            )
        }

        val snapId = if (batchAcc == null) {
            snapshotStore.recordOrNull("write_files (${planned.size} file(s))", localSnaps)?.id
        } else {
            null
        }
        val msg = planned.joinToString("\n") { pw ->
            val verb = if (pw.existed) "Overwrote" else "Created"
            "$verb ${pw.target.relPath} (${pw.bytes.size} bytes)"
        }
        val firstOverwrite = planned.firstOrNull { it.existed && it.prevBytes != null }
        val oldSnip = firstOverwrite?.prevBytes?.let { String(it, StandardCharsets.UTF_8).take(MAX_SNIPPET_CHARS) }
        val newSnip = firstOverwrite?.bytes?.let { String(it, StandardCharsets.UTF_8).take(MAX_SNIPPET_CHARS) }
        return ToolCallResult(redact(msg), isError = false, snapshotId = snapId, oldSnippet = oldSnip, newSnippet = newSnip)
    }

    private fun handleEditFiles(args: JsonObject, batchAcc: BatchSnapshotAccumulator?): ToolCallResult {
        val defaultPath = strArg(args, "path")
        val editsArr = args["edits"]?.jsonArray
            ?: throw CodedError("VALIDATION_ERROR", "edit_files requires edits array")
        val ops = editsArr.map { elem ->
            val obj = elem.jsonObject
            val rawPath = strArg(obj, "path") ?: defaultPath
                ?: throw CodedError("VALIDATION_ERROR", "edit_files entry requires path")
            val oldText = strArg(obj, "old_text")
                ?: throw CodedError("VALIDATION_ERROR", "edit_files entry requires old_text")
            val newText = strArg(obj, "new_text")
                ?: throw CodedError("VALIDATION_ERROR", "edit_files entry requires new_text")
            val replaceAll = boolArg(obj, "replace_all") ?: false
            val resolved = resolveReadableFile(rawPath)
            EditOp(resolved.relPath, oldText, newText, replaceAll)
        }

        var recordedSnapId: String? = null
        val planned = EditEngine.applyMultiFileEdits(
            pathGuard = pathGuard,
            edits = ops,
            snapshotStore = if (batchAcc == null) snapshotStore else null,
            onSnapshotRecorded = { entry -> recordedSnapId = entry?.id }
        )

        if (batchAcc != null) {
            for (p in planned) {
                val abs = p.absolutePath ?: pathGuard.resolve(p.relPath, requireWrite = true).absolutePath
                batchAcc.recordPreCaptured(abs, p.relPath, existedBefore = true, originalBytes = p.originalBytes)
                batchAcc.markMutated(p.relPath)
            }
        } else {
            workspaceFs.onFilesMutated(
                mutatedRelPaths = planned.map { it.relPath },
                deletedRelPaths = emptyList()
            )
        }

        val summary = planned.joinToString("\n") { p ->
            "Edited ${p.relPath} (${p.spans.sumOf { it.replacements }} replacement(s))"
        }
        val oldSnippet = ops.joinToString("\n---\n") { it.oldText }.take(MAX_SNIPPET_CHARS)
        val newSnippet = ops.joinToString("\n---\n") { it.newText }.take(MAX_SNIPPET_CHARS)
        return ToolCallResult(
            text = redact(summary),
            isError = false,
            snapshotId = recordedSnapId,
            oldSnippet = oldSnippet,
            newSnippet = newSnippet
        )
    }

    private fun handleDeleteFile(args: JsonObject, batchAcc: BatchSnapshotAccumulator?): ToolCallResult {
        val rawPath = strArg(args, "path") ?: throw CodedError("VALIDATION_ERROR", "delete_file requires path")
        val target = pathGuard.resolve(rawPath, requireWrite = true)
        if (pathGuard.isWorkspaceRoot(target.absolutePath)) {
            throw CodedError("INVALID_PATH", "Cannot delete workspace root folder")
        }
        if (!Files.exists(target.absolutePath)) {
            throw CodedError("NOT_FOUND", "File not found: ${target.relPath}")
        }
        if (Files.isDirectory(target.absolutePath)) {
            throw CodedError("INVALID_PATH", "Cannot delete directory with delete_file: ${target.relPath}")
        }
        val prevBytes = Files.readAllBytes(target.absolutePath)
        Files.delete(target.absolutePath)
        if (batchAcc != null) {
            batchAcc.recordPreCaptured(target.absolutePath, target.relPath, existedBefore = true, originalBytes = prevBytes)
            batchAcc.markDeleted(target.relPath)
        } else {
            workspaceFs.onFilesMutated(mutatedRelPaths = emptyList(), deletedRelPaths = listOf(target.relPath))
        }
        val snapId = if (batchAcc == null) {
            snapshotStore.recordOrNull(
                "delete_file ${target.relPath}",
                listOf(
                    FileSnapshot(
                        path = target.absolutePath,
                        relPath = target.relPath,
                        existedBefore = true,
                        previousBytes = prevBytes,
                        expectedAfterSha256 = null,
                        expectedDeleted = true
                    )
                )
            )?.id
        } else {
            null
        }
        return ToolCallResult(redact("Deleted ${target.relPath}"), isError = false, snapshotId = snapId)
    }

    private fun handleMoveFile(args: JsonObject, batchAcc: BatchSnapshotAccumulator?): ToolCallResult {
        val rawFrom = strArg(args, "from") ?: throw CodedError("VALIDATION_ERROR", "move_file requires from")
        val rawTo = strArg(args, "to") ?: throw CodedError("VALIDATION_ERROR", "move_file requires to")
        val src = pathGuard.resolve(rawFrom, requireWrite = true)
        val dst = pathGuard.resolve(rawTo, requireWrite = true)
        if (pathGuard.isWorkspaceRoot(src.absolutePath)) {
            throw CodedError("INVALID_PATH", "Cannot move workspace root folder")
        }
        if (!Files.exists(src.absolutePath)) {
            throw CodedError("NOT_FOUND", "Source not found: ${src.relPath}")
        }
        if (Files.exists(dst.absolutePath)) {
            throw CodedError("ALREADY_EXISTS", "Destination already exists: ${dst.relPath}")
        }
        val isDir = Files.isDirectory(src.absolutePath)
        if (isDir) {
            if (dst.absolutePath.startsWith(src.absolutePath)) {
                throw CodedError("INVALID_PATH", "Cannot move a directory into itself")
            }
            pathGuard.assertDirHasNoSensitiveFiles(src.absolutePath)
            pathGuard.assertDirHasNoGitInternal(src.absolutePath)
        }
        val isFile = !isDir
        val prevBytes = if (isFile) Files.readAllBytes(src.absolutePath) else null
        dst.absolutePath.parent?.let { Files.createDirectories(it) }
        Files.move(src.absolutePath, dst.absolutePath, StandardCopyOption.REPLACE_EXISTING)

        if (isFile) {
            if (batchAcc != null) {
                batchAcc.recordPreCaptured(src.absolutePath, src.relPath, existedBefore = true, originalBytes = prevBytes)
                batchAcc.recordPreCaptured(dst.absolutePath, dst.relPath, existedBefore = false, originalBytes = null)
                batchAcc.markDeleted(src.relPath)
                batchAcc.markMutated(dst.relPath)
            } else {
                workspaceFs.onFilesMutated(mutatedRelPaths = listOf(dst.relPath), deletedRelPaths = listOf(src.relPath))
            }
        }

        val snapId = if (batchAcc == null && isFile && prevBytes != null) {
            val dstSha = SnapshotStore.sha256Hex(prevBytes)
            snapshotStore.recordOrNull(
                "move_file ${src.relPath} -> ${dst.relPath}",
                listOf(
                    FileSnapshot(src.absolutePath, src.relPath, true, prevBytes, null, expectedDeleted = true),
                    FileSnapshot(dst.absolutePath, dst.relPath, false, null, dstSha, expectedDeleted = false)
                )
            )?.id
        } else {
            null
        }
        return ToolCallResult(redact("Moved ${src.relPath} -> ${dst.relPath}"), isError = false, snapshotId = snapId)
    }

    // -------------------------------------------------------------------------
    // Pure-Java Eclipse JGit tool (Direct / native path workspaces only)
    // -------------------------------------------------------------------------

    private fun findEnclosingGitRoot(target: ResolvedTarget): Path {
        val jailRoot = PathGuard.resolveCanonicalPath(target.rootPath)
        var cur: Path? = if (Files.isDirectory(target.absolutePath)) {
            target.absolutePath
        } else {
            target.absolutePath.parent
        }
        while (cur != null) {
            val canon = PathGuard.resolveCanonicalPath(cur)
            if (pathGuard.isOutsideJailRoot(jailRoot, canon)) break
            if (Files.exists(canon.resolve(".git"))) return canon
            if (canon == jailRoot) break
            cur = canon.parent
        }
        throw CodedError("NOT_FOUND", "Not a git repository within workspace: ${target.relPath}")
    }

    private fun handleGit(args: JsonObject): ToolCallResult {
        if (!workspaceFs.supportsNativeGit) {
            throw CodedError("UNSUPPORTED", "Git inspection requires native filesystem access (not available on SAF-only roots)")
        }
        val action = strArg(args, "action") ?: throw CodedError("VALIDATION_ERROR", "git requires action")
        val repoPathStr = strArg(args, "repo_path") ?: "."
        val repoTarget = pathGuard.resolve(repoPathStr, requireWrite = false)
        val gitRoot = findEnclosingGitRoot(repoTarget)
        val protectSecrets = pathGuard.isSecretGuardEnabled()

        Git.open(gitRoot.toFile()).use { git ->
            val out = when (action) {
                "status" -> {
                    val st = git.status().call()
                    val branch = git.repository.branch ?: "HEAD"
                    val lines = ArrayList<String>()
                    lines.add("## $branch")
                    fun appendSet(prefix: String, set: Set<String>) {
                        for (p in set.sorted()) {
                            if (protectSecrets && SecretGuard.isSensitiveRelPath(p)) continue
                            lines.add("$prefix $p")
                        }
                    }
                    appendSet("A ", st.added)
                    appendSet("M ", st.changed)
                    appendSet("D ", st.removed)
                    appendSet(" M", st.modified)
                    appendSet(" D", st.missing)
                    appendSet("??", st.untracked)
                    lines.joinToString("\n")
                }

                "diff" -> {
                    val staged = boolArg(args, "staged") ?: false
                    val repo = git.repository
                    val baos = ByteArrayOutputStream()
                    DiffFormatter(baos).use { formatter ->
                        formatter.setRepository(repo)
                        val oldTree = if (staged) {
                            val headTree = repo.resolve("HEAD^{tree}")
                            if (headTree != null) {
                                CanonicalTreeParser().apply {
                                    repo.newObjectReader().use { reader -> reset(reader, headTree) }
                                }
                            } else {
                                org.eclipse.jgit.treewalk.EmptyTreeIterator()
                            }
                        } else {
                            DirCacheIterator(repo.readDirCache())
                        }
                        val newTree = if (staged) {
                            DirCacheIterator(repo.readDirCache())
                        } else {
                            FileTreeIterator(repo)
                        }
                        val entries = formatter.scan(oldTree, newTree)
                        for (entry in entries) {
                            val pNew = entry.newPath
                            val pOld = entry.oldPath
                            if (protectSecrets && (SecretGuard.isSensitiveRelPath(pNew) || SecretGuard.isSensitiveRelPath(pOld))) {
                                continue
                            }
                            formatter.format(entry)
                        }
                        formatter.flush()
                    }
                    val txt = baos.toString(StandardCharsets.UTF_8.name()).trimEnd()
                    txt.ifEmpty { "(no diff)" }
                }

                "log" -> {
                    val limit = (intArg(args, "limit") ?: 20).coerceIn(1, 100)
                    try {
                        val commits = git.log().setMaxCount(limit).call()
                        commits.joinToString("\n") { c ->
                            "${c.name.take(7)} ${c.shortMessage}"
                        }.ifEmpty { "(no commits yet)" }
                    } catch (_: NoHeadException) {
                        "(no commits yet)"
                    }
                }

                "branches" -> {
                    val current = git.repository.branch
                    git.branchList().call().joinToString("\n") { ref ->
                        val short = ref.name.removePrefix("refs/heads/")
                        if (short == current) "* $short" else "  $short"
                    }.ifEmpty { "(no branches yet)" }
                }

                else -> throw CodedError("VALIDATION_ERROR", "Unsupported git action: $action")
            }
            return ToolCallResult(redact(out))
        }
    }

    // -------------------------------------------------------------------------
    // SSRF-guarded fetch_url
    // -------------------------------------------------------------------------

    private suspend fun handleFetchUrl(args: JsonObject): ToolCallResult {
        val rawUrl = strArg(args, "url") ?: throw CodedError("VALIDATION_ERROR", "fetch_url requires url")
        val rawMode = boolArg(args, "raw") ?: false
        val maxChars = (intArg(args, "max_chars") ?: 25_000).coerceIn(500, 100_000)
        val offset = (intArg(args, "offset") ?: 0).coerceAtLeast(0)

        val uri = NetworkGuard.validateFetchUrl(rawUrl) { host ->
            InetAddress.getAllByName(host).mapNotNull { it.hostAddress }
        }
        val body = urlFetcher(uri.toString())
        val cleaned = if (rawMode) body else htmlToReadableText(body, uri.toString())
        val sliced = when {
            offset <= 0 -> cleaned
            offset >= cleaned.length -> ""
            else -> cleaned.substring(offset)
        }
        return ToolCallResult(redact(sliced, maxChars = maxChars))
    }

    // -------------------------------------------------------------------------
    // Workflow tools: batch_read & batch
    // -------------------------------------------------------------------------

    private suspend fun handleBatchRead(args: JsonObject, authCtx: VerifiedAuthContext): ToolCallResult {
        val callsArr = args["calls"]?.jsonArray
            ?: throw CodedError("VALIDATION_ERROR", "batch_read requires calls array")
        val readOnlySet = toolList(authCtx).filter { it.annotations.readOnlyHint }.mapTo(HashSet()) { it.name }

        val results = coroutineScope {
            callsArr.mapIndexed { idx, elem ->
                async {
                    try {
                        val obj = elem as? JsonObject
                            ?: throw CodedError("VALIDATION_ERROR", "batch_read[$idx] must be a JSON object")
                        val tool = strArg(obj, "tool")
                            ?: throw CodedError("VALIDATION_ERROR", "Missing tool in batch_read[$idx]")
                        if (tool == "batch" || tool == "batch_read" || tool !in readOnlySet) {
                            ToolCallResult(
                                redact("Error [VALIDATION_ERROR]: Tool \"$tool\" is not permitted inside batch_read"),
                                isError = true
                            )
                        } else {
                            val subArgs = obj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                            dispatchTool(tool, subArgs, authCtx, batchAcc = null)
                        }
                    } catch (e: CodedError) {
                        ToolCallResult(redact("Error [${e.code}]: ${e.message}"), isError = true)
                    } catch (e: Exception) {
                        ToolCallResult(redact("Error: ${e.message ?: e::class.simpleName}"), isError = true)
                    }
                }
            }.awaitAll()
        }

        val failed = results.count { it.isError }
        val formatted = buildString {
            append("batch_read: ${results.size - failed}/${results.size} succeeded\n")
            results.forEachIndexed { idx, res ->
                val tool = (callsArr[idx] as? JsonObject)?.let { strArg(it, "tool") } ?: "?"
                append("\n=== [${idx + 1}/${results.size}] $tool ===\n")
                append(res.text)
                append('\n')
            }
        }
        return ToolCallResult(
            redact(formatted.trimEnd(), maxChars = 60_000),
            isError = failed == results.size && results.isNotEmpty()
        )
    }

    private suspend fun handleBatch(args: JsonObject, authCtx: VerifiedAuthContext): ToolCallResult {
        val callsArr = args["calls"]?.jsonArray
            ?: throw CodedError("VALIDATION_ERROR", "batch requires calls array")
        val stopOnError = boolArg(args, "stop_on_error") ?: true
        val acc = BatchSnapshotAccumulator()
        val results = ArrayList<Pair<String, ToolCallResult>>(callsArr.size)

        for ((idx, elem) in callsArr.withIndex()) {
            val obj = elem as? JsonObject
            val tool = obj?.let { strArg(it, "tool") }
            if (tool == null) {
                val err = ToolCallResult(redact("Error [VALIDATION_ERROR]: Missing tool in batch[$idx]"), isError = true)
                results.add("?" to err)
                if (stopOnError) break
                continue
            }
            if (tool == "batch" || tool == "batch_read") {
                val err = ToolCallResult(redact("Error [VALIDATION_ERROR]: Nested $tool is not permitted"), isError = true)
                results.add(tool to err)
                if (stopOnError) break
                continue
            }
            val subArgs = obj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
            val res = dispatchTool(tool, subArgs, authCtx, batchAcc = acc)
            results.add(tool to res)
            if (res.isError && stopOnError) break
        }

        if (acc.mutatedRelPaths.isNotEmpty() || acc.deletedRelPaths.isNotEmpty()) {
            workspaceFs.onFilesMutated(
                mutatedRelPaths = acc.mutatedRelPaths.toList(),
                deletedRelPaths = acc.deletedRelPaths.toList()
            )
        }

        val snaps = acc.toFileSnapshots()
        val unifiedSnapId = if (snaps.isNotEmpty()) {
            snapshotStore.recordOrNull("batch (${results.size} call(s))", snaps)?.id
        } else {
            null
        }
        val anyErr = results.any { it.second.isError }
        val formatted = buildString {
            append("batch: ${results.count { !it.second.isError }}/${results.size} succeeded\n")
            results.forEachIndexed { idx, (tool, res) ->
                append("\n=== [${idx + 1}/${results.size}] $tool ===\n")
                append(res.text)
                append('\n')
            }
        }
        return ToolCallResult(
            redact(formatted.trimEnd(), maxChars = 60_000),
            isError = anyErr,
            snapshotId = unifiedSnapId
        )
    }
}
