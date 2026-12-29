package com.ricogate.mcp.tools

import com.ricogate.mcp.security.CodedError
import com.ricogate.mcp.security.PathGuard
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

data class EditOp(
    val path: String,
    val oldText: String,
    val newText: String,
    val replaceAll: Boolean = false
)

data class EditSpan(
    val startLine: Int,
    val endLine: Int,
    val replacements: Int
)

data class SingleEditResult(
    val updatedText: String,
    val span: EditSpan
)

data class PlannedFileEdit(
    val relPath: String,
    val originalBytes: ByteArray,
    val updatedBytes: ByteArray,
    val spans: List<EditSpan>,
    val absolutePath: Path? = null
)

object EditEngine {
    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val BOILERPLATE_REGEX = Regex("^[{}\\[\\]();,]+$")

    private fun detectMajorityCrlf(text: String): Boolean {
        var crlf = 0
        var lf = 0
        for (i in text.indices) {
            if (text[i] == '\n') {
                lf++
                if (i > 0 && text[i - 1] == '\r') crlf++
            }
        }
        return crlf > 0 && crlf >= (lf - crlf)
    }

    private fun findAllOccurrences(haystack: String, needle: String): List<Int> {
        val positions = ArrayList<Int>()
        var idx = haystack.indexOf(needle)
        while (idx >= 0) {
            positions.add(idx)
            idx = haystack.indexOf(needle, idx + needle.length)
        }
        return positions
    }

    private fun lineNumberAt(normText: String, index: Int): Int {
        var line = 1
        for (i in 0 until index.coerceAtMost(normText.length)) {
            if (normText[i] == '\n') line++
        }
        return line
    }

    private fun lineSpanAt(normText: String, index: Int, length: Int): Pair<Int, Int> {
        val startLine = lineNumberAt(normText, index)
        var extraLines = 0
        val end = (index + length).coerceAtMost(normText.length)
        for (i in index until end) {
            if (normText[i] == '\n') extraLines++
        }
        return startLine to (startLine + extraLines)
    }

    private fun findClosestRegion(normText: String, normOld: String): Triple<Int, Int, String>? {
        val fileLines = normText.split('\n')
        val totalLines = fileLines.size
        if (totalLines == 0 || (totalLines == 1 && fileLines[0].isEmpty())) return null

        val oldLines = normOld.split('\n')
        val anchor = oldLines.map { it.trim() }
            .firstOrNull { it.length >= 4 && !BOILERPLATE_REGEX.matches(it) }
            ?: return null

        var matchIdx = fileLines.indexOfFirst { it.trim() == anchor }
        if (matchIdx < 0 && anchor.length >= 6) {
            matchIdx = fileLines.indexOfFirst { line ->
                val t = line.trim()
                t.length >= 6 && (t.contains(anchor) || anchor.contains(t))
            }
        }
        if (matchIdx < 0) return null

        val winSize = minOf(totalLines, maxOf(minOf(oldLines.size + 4, 14), 6))
        val bestStart = maxOf(0, minOf(totalLines - winSize, matchIdx - 2))
        val startLine = bestStart + 1
        val endLine = minOf(totalLines, bestStart + winSize)
        val snippet = (bestStart until endLine).joinToString("\n") { idx ->
            val raw = fileLines[idx]
            val clipped = if (raw.length > 160) raw.substring(0, 157) + "..." else raw
            "  ${(idx + 1).toString().padStart(4)} | $clipped"
        }
        return Triple(startLine, endLine, snippet)
    }

    private fun formatMultiMatchError(relPath: String, fileLines: List<String>, matchLines: List<Int>): String {
        val maxSnippets = minOf(matchLines.size, 5)
        val blocks = (0 until maxSnippets).map { i ->
            val ln = matchLines[i]
            val from = maxOf(1, ln - 1)
            val to = minOf(fileLines.size, ln + 1)
            val ctx = (from..to).joinToString("\n") { cur ->
                val raw = fileLines.getOrElse(cur - 1) { "" }
                val clipped = if (raw.length > 140) raw.substring(0, 137) + "..." else raw
                val marker = if (cur == ln) ">" else " "
                "  $marker ${cur.toString().padStart(4)}|$clipped"
            }
            "Match ${i + 1} (line $ln):\n$ctx"
        }
        val more = if (matchLines.size > maxSnippets) "\n... (+${matchLines.size - maxSnippets} more matches)" else ""
        return "old_text matched ${matchLines.size} times in $relPath (lines ${matchLines.joinToString(", ")}). " +
            "Include 2-3 surrounding lines so the match is unique, or pass replace_all: true.\n\n" +
            blocks.joinToString("\n\n") + more
    }

    fun applySingleEdit(
        text: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean = false,
        relPath: String = ""
    ): SingleEditResult {
        if (oldText.isEmpty()) {
            throw CodedError("VALIDATION_ERROR", "old_text must be a non-empty string")
        }
        val hadCrlf = detectMajorityCrlf(text)
        val normText = text.replace("\r\n", "\n")
        val normOld = oldText.replace("\r\n", "\n")
        val normNew = newText.replace("\r\n", "\n")
        val fileLines = normText.split('\n')
        val positions = findAllOccurrences(normText, normOld)

        if (positions.isNotEmpty()) {
            if (!replaceAll && positions.size > 1) {
                val lines = positions.map { lineNumberAt(normText, it) }
                throw CodedError("EDIT_AMBIGUOUS", formatMultiMatchError(relPath, fileLines, lines))
            }
            val (startLine, endLine) = lineSpanAt(normText, positions[0], normOld.length)
            var updated = if (replaceAll) {
                normText.replace(normOld, normNew)
            } else {
                normText.substring(0, positions[0]) + normNew + normText.substring(positions[0] + normOld.length)
            }
            if (hadCrlf) {
                updated = updated.replace("\n", "\r\n")
            }
            return SingleEditResult(
                updatedText = updated,
                span = EditSpan(
                    startLine = startLine,
                    endLine = endLine,
                    replacements = if (replaceAll) positions.size else 1
                )
            )
        }

        val closest = findClosestRegion(normText, normOld)
        if (closest != null) {
            throw CodedError(
                "EDIT_NOT_FOUND",
                "old_text not found in $relPath (${fileLines.size} lines). " +
                    "Closest region on disk (lines ${closest.first}-${closest.second}):\n${closest.third}"
            )
        }
        throw CodedError(
            "EDIT_NOT_FOUND",
            "old_text not found in $relPath (${fileLines.size} lines)."
        )
    }

    internal fun atomicWriteBytes(target: Path, bytes: ByteArray) {
        val parent = target.parent ?: Path.of(".")
        Files.createDirectories(parent)
        val tmp = parent.resolve(".ricogate-tmp-${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.write(tmp, bytes)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                // Android FUSE / sdcardfs fallback when ATOMIC_MOVE fails with generic IOException
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            try {
                Files.deleteIfExists(tmp)
            } catch (_: Exception) {
            }
        }
    }

    fun applyMultiFileEdits(
        pathGuard: PathGuard,
        edits: List<EditOp>,
        snapshotStore: SnapshotStore? = null,
        onSnapshotRecorded: ((SnapshotEntry?) -> Unit)? = null
    ): List<PlannedFileEdit> {
        if (edits.isEmpty()) {
            throw CodedError("VALIDATION_ERROR", "edits list must not be empty")
        }

        data class WorkingFile(
            val absPath: Path,
            val relPath: String,
            val originalBytes: ByteArray,
            val hasBom: Boolean,
            var currentText: String,
            val spans: MutableList<EditSpan> = mutableListOf()
        )

        val workingByPath = LinkedHashMap<Path, WorkingFile>()

        // Pass 1: Validate every path and plan every edit strictly in memory (zero disk writes)
        for (op in edits) {
            val resolved = pathGuard.resolve(op.path, requireWrite = true)
            val working = workingByPath.getOrPut(resolved.absolutePath) {
                if (!Files.exists(resolved.absolutePath) || Files.isDirectory(resolved.absolutePath)) {
                    throw CodedError("NOT_FOUND", "File not found: ${resolved.relPath}")
                }
                val rawBytes = Files.readAllBytes(resolved.absolutePath)
                val hasBom = rawBytes.size >= 3 &&
                    rawBytes[0] == UTF8_BOM[0] &&
                    rawBytes[1] == UTF8_BOM[1] &&
                    rawBytes[2] == UTF8_BOM[2]
                val decoded = if (hasBom) {
                    String(rawBytes, 3, rawBytes.size - 3, StandardCharsets.UTF_8)
                } else {
                    String(rawBytes, StandardCharsets.UTF_8)
                }
                WorkingFile(
                    absPath = resolved.absolutePath,
                    relPath = resolved.relPath,
                    originalBytes = rawBytes,
                    hasBom = hasBom,
                    currentText = decoded
                )
            }
            val res = applySingleEdit(
                text = working.currentText,
                oldText = op.oldText,
                newText = op.newText,
                replaceAll = op.replaceAll,
                relPath = working.relPath
            )
            working.currentText = res.updatedText
            working.spans.add(res.span)
        }

        // Encode updated bytes before writing
        val planned = workingByPath.values.map { wf ->
            val bodyBytes = wf.currentText.toByteArray(StandardCharsets.UTF_8)
            val finalBytes = if (wf.hasBom) UTF8_BOM + bodyBytes else bodyBytes
            wf.absPath to PlannedFileEdit(
                relPath = wf.relPath,
                originalBytes = wf.originalBytes,
                updatedBytes = finalBytes,
                spans = wf.spans.toList(),
                absolutePath = wf.absPath
            )
        }

        // Pass 2: Atomic write to disk with rollback on mid-write I/O error
        val writtenSoFar = ArrayList<Pair<Path, ByteArray>>(planned.size)
        val fileSnapshots = ArrayList<FileSnapshot>(planned.size)
        try {
            for ((absPath, plan) in planned) {
                atomicWriteBytes(absPath, plan.updatedBytes)
                writtenSoFar.add(absPath to plan.originalBytes)
                fileSnapshots.add(
                    FileSnapshot(
                        path = absPath,
                        relPath = plan.relPath,
                        existedBefore = true,
                        previousBytes = plan.originalBytes,
                        expectedAfterSha256 = SnapshotStore.sha256Hex(plan.updatedBytes)
                    )
                )
            }
        } catch (t: Throwable) {
            for ((p, origBytes) in writtenSoFar.asReversed()) {
                runCatching { atomicWriteBytes(p, origBytes) }
            }
            throw t
        }

        if (snapshotStore != null) {
            val summary = if (planned.size == 1) {
                "edit_files ${planned[0].second.relPath}"
            } else {
                "edit_files (${planned.size} files)"
            }
            val recorded = snapshotStore.recordOrNull(summary, fileSnapshots)
            onSnapshotRecorded?.invoke(recorded)
        } else {
            onSnapshotRecorded?.invoke(null)
        }

        return planned.map { it.second }
    }
}
