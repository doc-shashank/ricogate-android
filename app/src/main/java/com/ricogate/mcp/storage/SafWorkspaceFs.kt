package com.ricogate.mcp.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.ricogate.mcp.security.SecretGuard
import com.ricogate.mcp.tools.WorkspaceFs
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-JVM testable path <-> SAF documentId index that enforces traversal and Secret Guard checks.
 */
class SafTreeIndex {
    data class Entry(
        val relPosix: String,
        val documentId: String,
        val isDirectory: Boolean
    )

    private val byRelPath = ConcurrentHashMap<String, Entry>()

    fun clear() {
        byRelPath.clear()
    }

    fun register(relPosix: String, documentId: String, isDirectory: Boolean) {
        val norm = normalizeSafeRelPath(relPosix)
        byRelPath[norm] = Entry(norm, documentId, isDirectory)
    }

    fun remove(relPosix: String) {
        val norm = normalizeSafeRelPath(relPosix)
        byRelPath.remove(norm)
    }

    fun resolveDocumentId(relPosix: String, protectSecrets: Boolean = true): String? {
        val norm = normalizeSafeRelPath(relPosix)
        if (protectSecrets && SecretGuard.isSensitiveRelPath(norm)) {
            return null
        }
        return byRelPath[norm]?.documentId
    }

    fun listEntries(protectSecrets: Boolean = true): List<Entry> =
        byRelPath.values
            .filter { !protectSecrets || !SecretGuard.isSensitiveRelPath(it.relPosix) }
            .sortedBy { it.relPosix }

    companion object {
        fun normalizeSafeRelPath(raw: String): String {
            val cleaned = raw.replace('\\', '/').trim().trimStart('/')
            if (cleaned.isEmpty() || cleaned == ".") return "."
            val segs = cleaned.split('/').filter { it.isNotEmpty() }
            for (seg in segs) {
                if (seg == ".." || seg == ".") {
                    throw IllegalArgumentException("Path traversal segment is not permitted in SAF tree: $raw")
                }
            }
            return segs.joinToString("/")
        }
    }
}

/**
 * Google Play-compliant Storage Access Framework (SAF) workspace adapter.
 * Uses ACTION_OPEN_DOCUMENT_TREE + takePersistableUriPermission and DocumentsContract queries
 * to index and mirror text files into an app-private workspace cache directory (supportsNativeGit = false),
 * with full bidirectional write-back (create, update, delete) via [onFilesMutated].
 */
class SafWorkspaceFs(
    private val context: Context,
    private val treeUri: Uri,
    override val primaryRoot: Path,
    private val onSyncError: ((String) -> Unit)? = null
) : WorkspaceFs {
    override val supportsNativeGit: Boolean = false

    val index: SafTreeIndex = SafTreeIndex()

    private fun cleanDirectoryContents(dir: Path) {
        val rootFile = dir.toFile()
        if (rootFile.exists()) {
            rootFile.listFiles()?.forEach { child ->
                child.deleteRecursively()
            }
        }
    }

    fun reindexAndSyncToCache(maxFiles: Int = 500, maxFileBytes: Long = 2L * 1024L * 1024L): Int {
        index.clear()
        Files.createDirectories(primaryRoot)
        cleanDirectoryContents(primaryRoot)
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        var synced = 0

        fun walkTree(parentDocId: String, prefix: String) {
            if (synced >= maxFiles) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

                while (cursor.moveToNext() && synced < maxFiles) {
                    val docId = cursor.getString(idCol) ?: continue
                    val name = cursor.getString(nameCol) ?: continue
                    val mime = cursor.getString(mimeCol) ?: ""
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    if (name == ".git" || name == "node_modules" || name == "build") continue

                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (SecretGuard.isSensitiveRelPath(rel)) continue

                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    index.register(rel, docId, isDir)
                    if (isDir) {
                        Files.createDirectories(primaryRoot.resolve(rel))
                        walkTree(docId, rel)
                    } else if (size in 0..maxFileBytes || size < 0L) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val dest = primaryRoot.resolve(rel)
                        dest.parent?.let { Files.createDirectories(it) }
                        var exceeded = false
                        context.contentResolver.openInputStream(docUri)?.use { input ->
                            Files.newOutputStream(dest).use { output ->
                                val buf = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > maxFileBytes) {
                                        exceeded = true
                                        break
                                    }
                                    output.write(buf, 0, n)
                                }
                            }
                        }
                        if (exceeded) {
                            runCatching { Files.deleteIfExists(dest) }
                        } else {
                            synced++
                        }
                    }
                }
            }
        }

        walkTree(rootDocId, "")
        return synced
    }

    private fun ensureParentDirDocId(parentRel: String): String? {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        if (parentRel.isEmpty() || parentRel == ".") return rootDocId
        index.resolveDocumentId(parentRel, protectSecrets = true)?.let { return it }

        val segs = parentRel.split('/').filter { it.isNotEmpty() }
        var curDocId = rootDocId
        var curRel = ""
        for (seg in segs) {
            curRel = if (curRel.isEmpty()) seg else "$curRel/$seg"
            val existing = index.resolveDocumentId(curRel, protectSecrets = true)
            if (existing != null) {
                curDocId = existing
                continue
            }
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, curDocId)
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                seg
            ) ?: return null
            val createdId = DocumentsContract.getDocumentId(createdUri)
            index.register(curRel, createdId, isDirectory = true)
            curDocId = createdId
        }
        return curDocId
    }

    private fun mimeForFileName(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".md") -> "text/markdown"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".xml") -> "application/xml"
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "text/javascript"
            lower.endsWith(".csv") -> "text/csv"
            else -> "text/plain"
        }
    }

    fun writeBackFile(relPosix: String): Boolean {
        val norm = SafTreeIndex.normalizeSafeRelPath(relPosix)
        if (SecretGuard.isSensitiveRelPath(norm)) return false
        val src = primaryRoot.resolve(norm)
        if (!Files.isRegularFile(src)) return false

        var docId = index.resolveDocumentId(norm, protectSecrets = true)
        if (docId == null) {
            val slashIdx = norm.lastIndexOf('/')
            val parentRel = if (slashIdx > 0) norm.substring(0, slashIdx) else ""
            val fileName = if (slashIdx >= 0) norm.substring(slashIdx + 1) else norm
            val parentDocId = ensureParentDirDocId(parentRel) ?: return false
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                mimeForFileName(fileName),
                fileName
            ) ?: return false
            docId = DocumentsContract.getDocumentId(createdUri)
            index.register(norm, docId, isDirectory = false)
        }

        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        context.contentResolver.openOutputStream(docUri, "wt")?.use { out ->
            Files.newInputStream(src).use { input ->
                input.copyTo(out)
            }
        } ?: return false
        return true
    }

    fun deleteRemoteFile(relPosix: String): Boolean {
        val norm = SafTreeIndex.normalizeSafeRelPath(relPosix)
        val docId = index.resolveDocumentId(norm, protectSecrets = true) ?: return false
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val deleted = try {
            DocumentsContract.deleteDocument(context.contentResolver, docUri)
        } catch (_: Exception) {
            false
        }
        if (deleted) {
            index.remove(norm)
        }
        return deleted
    }

    override fun onFilesMutated(mutatedRelPaths: List<String>, deletedRelPaths: List<String>) {
        for (rel in mutatedRelPaths) {
            if (rel.startsWith("@")) continue
            try {
                if (!writeBackFile(rel)) {
                    onSyncError?.invoke("SAF write-back skipped or failed for $rel")
                }
            } catch (e: Exception) {
                onSyncError?.invoke("SAF write-back error for $rel: ${e.message}")
            }
        }
        for (rel in deletedRelPaths) {
            if (rel.startsWith("@")) continue
            try {
                deleteRemoteFile(rel)
            } catch (e: Exception) {
                onSyncError?.invoke("SAF delete error for $rel: ${e.message}")
            }
        }
    }

    companion object {
        fun defaultSandboxDir(context: Context): Path {
            val dir = File(context.filesDir, "workspaces/default")
            if (!dir.exists()) dir.mkdirs()
            return dir.toPath()
        }
    }
}
