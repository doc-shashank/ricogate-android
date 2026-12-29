package com.ricogate.mcp.tools

import com.ricogate.mcp.security.CodedError
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

data class FileSnapshot(
    val path: Path,
    val relPath: String,
    val existedBefore: Boolean,
    val previousBytes: ByteArray?,
    val expectedAfterSha256: String?,
    val expectedDeleted: Boolean = false
)

data class SnapshotEntry(
    val id: String,
    val summary: String,
    val createdAtMs: Long,
    val files: List<FileSnapshot>,
    val totalBytes: Long,
    val reverted: Boolean = false
)

data class RevertResult(
    val snapshotId: String,
    val restoredPaths: List<String>,
    val writtenPaths: List<String> = emptyList(),
    val deletedPaths: List<String> = emptyList()
)

class SnapshotStore(
    private val maxEntries: Int = 30,
    private val maxTotalBytes: Long = 20L * 1024L * 1024L
) {
    private val entries = ArrayDeque<SnapshotEntry>()
    private val idCounter = AtomicLong(1L)

    @Synchronized
    fun recordOrNull(summary: String, files: List<FileSnapshot>): SnapshotEntry? {
        val now = System.currentTimeMillis()
        val bytes = files.sumOf { (it.previousBytes?.size ?: 0).toLong() }
        if (bytes > maxTotalBytes) {
            return null
        }
        val entry = SnapshotEntry(
            id = "snap_${idCounter.getAndIncrement()}_$now",
            summary = summary,
            createdAtMs = now,
            files = files.toList(),
            totalBytes = bytes,
            reverted = false
        )
        entries.addLast(entry)
        prune()
        return if (entries.any { it.id == entry.id }) entry else null
    }

    @Synchronized
    fun record(summary: String, files: List<FileSnapshot>): SnapshotEntry {
        val retained = recordOrNull(summary, files)
        if (retained != null) return retained
        val now = System.currentTimeMillis()
        val bytes = files.sumOf { (it.previousBytes?.size ?: 0).toLong() }
        return SnapshotEntry(
            id = "snap_${idCounter.getAndIncrement()}_$now",
            summary = summary,
            createdAtMs = now,
            files = files.toList(),
            totalBytes = bytes,
            reverted = false
        )
    }

    @Synchronized
    fun list(): List<SnapshotEntry> = entries.toList().reversed()

    @Synchronized
    fun latestUnreverted(): SnapshotEntry? = entries.lastOrNull { !it.reverted }

    @Synchronized
    fun revert(snapshotId: String, checkConflicts: Boolean = true): RevertResult {
        val idx = entries.indexOfFirst { it.id == snapshotId }
        if (idx < 0) {
            throw CodedError("NOT_FOUND", "Snapshot not found: $snapshotId")
        }
        val entry = entries[idx]

        if (checkConflicts) {
            for (snap in entry.files) {
                if (snap.expectedDeleted && Files.exists(snap.path)) {
                    throw CodedError(
                        "CONFLICT",
                        "File \"${snap.relPath}\" was recreated externally since deletion"
                    )
                }
                val expected = snap.expectedAfterSha256
                if (expected != null) {
                    if (!Files.exists(snap.path)) {
                        throw CodedError(
                            "CONFLICT",
                            "File \"${snap.relPath}\" was deleted externally since this edit"
                        )
                    }
                    val actualHash = sha256Hex(Files.readAllBytes(snap.path))
                    if (actualHash != expected) {
                        throw CodedError(
                            "CONFLICT",
                            "File \"${snap.relPath}\" was modified externally since this edit"
                        )
                    }
                }
            }
        }

        val restored = ArrayList<String>(entry.files.size)
        val written = ArrayList<String>()
        val deleted = ArrayList<String>()
        for (snap in entry.files) {
            if (snap.existedBefore) {
                val prev = snap.previousBytes ?: ByteArray(0)
                EditEngine.atomicWriteBytes(snap.path, prev)
                written.add(snap.relPath)
            } else {
                Files.deleteIfExists(snap.path)
                deleted.add(snap.relPath)
            }
            restored.add(snap.relPath)
        }

        entries[idx] = entry.copy(reverted = true)

        return RevertResult(
            snapshotId = entry.id,
            restoredPaths = restored,
            writtenPaths = written,
            deletedPaths = deleted
        )
    }

    private fun prune() {
        while (entries.size > maxEntries) {
            entries.removeFirst()
        }
        var total = entries.sumOf { it.totalBytes }
        while (entries.size > 1 && total > maxTotalBytes) {
            val removed = entries.removeFirst()
            total -= removed.totalBytes
        }
        if (entries.size == 1 && entries.first().totalBytes > maxTotalBytes) {
            entries.removeFirst()
        }
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format("%02x", b))
            }
            return sb.toString()
        }
    }
}
