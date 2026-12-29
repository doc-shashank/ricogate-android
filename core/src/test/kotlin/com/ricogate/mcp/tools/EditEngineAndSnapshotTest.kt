package com.ricogate.mcp.tools

import com.ricogate.mcp.security.CodedError
import com.ricogate.mcp.security.PathGuard
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class EditEngineAndSnapshotTest {

    @Test
    fun `single edit updates exact match and preserves CRLF line endings`() {
        val original = "line1\r\nval x = 1\r\nline3\r\n"
        val result = EditEngine.applySingleEdit(
            text = original,
            oldText = "val x = 1",
            newText = "val x = 42",
            relPath = "Sample.kt"
        )
        assertEquals("line1\r\nval x = 42\r\nline3\r\n", result.updatedText)
        assertEquals(2, result.span.startLine)
        assertEquals(2, result.span.endLine)
        assertEquals(1, result.span.replacements)
    }

    @Test
    fun `ambiguous edit throws EDIT_AMBIGUOUS unless replaceAll is true`() {
        val original = "alpha\nbeta\nalpha\n"
        val err = assertThrows(CodedError::class.java) {
            EditEngine.applySingleEdit(original, "alpha", "gamma", replaceAll = false, relPath = "dup.txt")
        }
        assertEquals("EDIT_AMBIGUOUS", err.code)
        assertTrue(err.message.contains("1, 3"), "Expected match line numbers in error: ${err.message}")

        val replaced = EditEngine.applySingleEdit(original, "alpha", "gamma", replaceAll = true, relPath = "dup.txt")
        assertEquals("gamma\nbeta\ngamma\n", replaced.updatedText)
        assertEquals(2, replaced.span.replacements)
    }

    @Test
    fun `missing edit target throws EDIT_NOT_FOUND with closest region snippet`() {
        val original = "fun greet() {\n    println(\"hello world\")\n}\n"
        val err = assertThrows(CodedError::class.java) {
            EditEngine.applySingleEdit(
                text = original,
                oldText = "fun greet() {\n    println(\"goodbye\")\n}",
                newText = "fun greet() {}",
                relPath = "Greet.kt"
            )
        }
        assertEquals("EDIT_NOT_FOUND", err.code)
        assertTrue(err.message.contains("println(\"hello world\")"), "Expected closest region hint in error")
    }

    @Test
    fun `multi-file edit is atomic across files and preserves UTF-8 BOM`(@TempDir temp: Path) {
        val fileA = temp.resolve("a.txt")
        val fileB = temp.resolve("b.txt")
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        Files.write(fileA, bomBytes + "first = 1\n".toByteArray(StandardCharsets.UTF_8))
        Files.writeString(fileB, "second = 2\n")

        val guard = PathGuard(primaryRoot = temp)
        val snapshots = SnapshotStore()

        // Failing second edit must leave fileA untouched on disk (2-pass atomicity)
        val err = assertThrows(CodedError::class.java) {
            EditEngine.applyMultiFileEdits(
                pathGuard = guard,
                edits = listOf(
                    EditOp("a.txt", "first = 1", "first = 99"),
                    EditOp("b.txt", "DOES_NOT_EXIST", "second = 99")
                ),
                snapshotStore = snapshots
            )
        }
        assertEquals("EDIT_NOT_FOUND", err.code)
        assertArrayEquals(bomBytes + "first = 1\n".toByteArray(StandardCharsets.UTF_8), Files.readAllBytes(fileA))
        assertTrue(snapshots.list().isEmpty(), "Failed edit must not record a snapshot")

        // Succeeding multi-file edit preserves BOM and records 1 undo snapshot
        EditEngine.applyMultiFileEdits(
            pathGuard = guard,
            edits = listOf(
                EditOp("a.txt", "first = 1", "first = 99"),
                EditOp("b.txt", "second = 2", "second = 88")
            ),
            snapshotStore = snapshots
        )
        assertArrayEquals(bomBytes + "first = 99\n".toByteArray(StandardCharsets.UTF_8), Files.readAllBytes(fileA))
        assertEquals("second = 88\n", Files.readString(fileB))
        assertEquals(1, snapshots.list().size)

        // 1-tap Undo restores exact original bytes (including BOM)
        val snapId = snapshots.list().first().id
        val reverted = snapshots.revert(snapId)
        assertEquals(listOf("a.txt", "b.txt"), reverted.restoredPaths)
        assertArrayEquals(bomBytes + "first = 1\n".toByteArray(StandardCharsets.UTF_8), Files.readAllBytes(fileA))
        assertEquals("second = 2\n", Files.readString(fileB))
    }

    @Test
    fun `snapshot store detects external modification conflict and enforces byte budget`(@TempDir temp: Path) {
        val file = temp.resolve("doc.txt")
        Files.writeString(file, "v1")
        val guard = PathGuard(primaryRoot = temp)
        val smallStore = SnapshotStore(maxEntries = 10, maxTotalBytes = 32L)

        EditEngine.applyMultiFileEdits(
            pathGuard = guard,
            edits = listOf(EditOp("doc.txt", "v1", "v2")),
            snapshotStore = smallStore
        )
        val snapId = smallStore.list().first().id

        // External manual edit by user on Android
        Files.writeString(file, "manual user edit")
        val conflict = assertThrows(CodedError::class.java) {
            smallStore.revert(snapId, checkConflicts = true)
        }
        assertEquals("CONFLICT", conflict.code)

        // Eviction under byte budget
        val bigFile = temp.resolve("big.txt")
        Files.writeString(bigFile, "0123456789ABCDEFGHIJKLMNOPQRSTU") // 31 bytes (unique target + exceeds 32B cap with v1)
        EditEngine.applyMultiFileEdits(
            pathGuard = guard,
            edits = listOf(EditOp("big.txt", "0123456789", "abcdefghij")),
            snapshotStore = smallStore
        )
        assertTrue(smallStore.list().sumOf { it.totalBytes } <= 32L)
        assertFalse(smallStore.list().any { it.id == snapId }, "Oldest snapshot should be evicted under byte cap")
    }
}
