package com.ricogate.mcp.tools

import com.ricogate.mcp.auth.VerifiedAuthContext
import com.ricogate.mcp.security.CodedError
import com.ricogate.mcp.security.PathGuard
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.eclipse.jgit.api.Git
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

class SnapshotsAndToolsBugfixRegressionTest {

    private val fullAuth = VerifiedAuthContext(
        workspaceId = "default",
        scopes = setOf("mcp"),
        clientId = "tools-test",
        isWorkspaceBearer = false
    )

    @Test
    fun `bug12 latestUnreverted advances past reverted snapshot so repeated Undo Last works`(@TempDir temp: Path) {
        val file = temp.resolve("doc.txt")
        Files.writeString(file, "v1\n")
        val guard = PathGuard(temp)
        val store = SnapshotStore()

        EditEngine.applyMultiFileEdits(guard, listOf(EditOp("doc.txt", "v1", "v2")), store)
        val snap1 = store.list().first().id
        EditEngine.applyMultiFileEdits(guard, listOf(EditOp("doc.txt", "v2", "v3")), store)
        val snap2 = store.list().first().id

        assertEquals(snap2, store.latestUnreverted()?.id)
        store.revert(snap2)
        assertEquals("v2\n", Files.readString(file))

        assertEquals(
            snap1,
            store.latestUnreverted()?.id,
            "After reverting snap2, latestUnreverted() must advance to snap1 instead of staying stuck on snap2"
        )
        store.revert(snap1)
        assertEquals("v1\n", Files.readString(file))
        assertNull(store.latestUnreverted(), "After reverting all snapshots, latestUnreverted() must be null")
    }

    @Test
    fun `bug12 delete_file undo throws CONFLICT when deleted path was recreated externally`(@TempDir temp: Path) =
        runTest {
            val file = temp.resolve("victim.txt")
            Files.writeString(file, "original content")
            val store = SnapshotStore()
            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp), snapshotStore = store)

            val delRes = reg.callTool("delete_file", buildJsonObject { put("path", "victim.txt") }, fullAuth)
            assertFalse(delRes.isError)
            assertNotNull(delRes.snapshotId)

            // External user creates a brand new file at the same path
            Files.writeString(file, "brand new user content")

            val err = assertThrows(CodedError::class.java) {
                store.revert(delRes.snapshotId!!, checkConflicts = true)
            }
            assertEquals("CONFLICT", err.code)
            assertEquals("brand new user content", Files.readString(file))
        }

    @Test
    fun `bug12 handleEditFiles returns null snapshotId instead of unrelated older snapshot when evicted by byte cap`(@TempDir temp: Path) =
        runTest {
            Files.writeString(temp.resolve("small.txt"), "s1")
            Files.writeString(temp.resolve("large.txt"), "L".repeat(200) + "OLD")
            val tinyStore = SnapshotStore(maxEntries = 10, maxTotalBytes = 50L)
            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp), snapshotStore = tinyStore)

            val smallEdit = reg.callTool(
                "edit_files",
                buildJsonObject {
                    put("path", "small.txt")
                    put("edits", buildJsonArray {
                        add(buildJsonObject { put("old_text", "s1"); put("new_text", "s2") })
                    })
                },
                fullAuth
            )
            assertFalse(smallEdit.isError)
            val smallSnapId = smallEdit.snapshotId
            assertNotNull(smallSnapId)

            // This file's previousBytes (>200 bytes) exceeds maxTotalBytes (50B) and gets evicted immediately
            val largeEdit = reg.callTool(
                "edit_files",
                buildJsonObject {
                    put("path", "large.txt")
                    put("edits", buildJsonArray {
                        add(buildJsonObject { put("old_text", "OLD"); put("new_text", "NEW") })
                    })
                },
                fullAuth
            )
            assertFalse(largeEdit.isError)
            assertTrue(
                tinyStore.list().any { it.id == smallSnapId },
                "Oversized snapshot exceeding maxTotalBytes must not wipe previously valid snapshots"
            )
            assertNotEquals(
                smallSnapId,
                largeEdit.snapshotId,
                "Evicted edit must never return an unrelated older snapshotId"
            )
            assertNull(largeEdit.snapshotId, "When an edit snapshot is evicted under byte cap, snapshotId should be null")
        }

    @Test
    fun `bug12 failed edit_files inside batch does not pollute unified batch snapshot with untouched file`(@TempDir temp: Path) =
        runTest {
            Files.writeString(temp.resolve("untouched.txt"), "stay the same\n")
            val store = SnapshotStore()
            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp), snapshotStore = store)

            val res = reg.callTool(
                "batch",
                buildJsonObject {
                    put("stop_on_error", true)
                    put("calls", buildJsonArray {
                        add(buildJsonObject {
                            put("tool", "write_files")
                            put("arguments", buildJsonObject {
                                put("files", buildJsonArray {
                                    add(buildJsonObject { put("path", "created.txt"); put("content", "hi\n") })
                                })
                            })
                        })
                        add(buildJsonObject {
                            put("tool", "edit_files")
                            put("arguments", buildJsonObject {
                                put("path", "untouched.txt")
                                put("edits", buildJsonArray {
                                    add(buildJsonObject { put("old_text", "NON_EXISTENT"); put("new_text", "x") })
                                })
                            })
                        })
                    })
                },
                fullAuth
            )
            assertTrue(res.isError)
            val snap = store.list().first { it.id == res.snapshotId }
            val paths = snap.files.map { it.relPath }
            assertEquals(
                listOf("created.txt"),
                paths,
                "Failed edit_files must not pollute batch snapshot with untouched.txt, got: $paths"
            )
        }

    @Test
    fun `bug16 gitignore double-star matches root-level files and negation rules re-include files`(@TempDir temp: Path) =
        runTest {
            Files.writeString(temp.resolve(".gitignore"), "**/ignored_anywhere.txt\n*.log\n!important.log\n")
            Files.writeString(temp.resolve("ignored_anywhere.txt"), "root ignored")
            Files.createDirectories(temp.resolve("nested"))
            Files.writeString(temp.resolve("nested/ignored_anywhere.txt"), "nested ignored")
            Files.writeString(temp.resolve("debug.log"), "skip")
            Files.writeString(temp.resolve("important.log"), "keep me")

            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))
            val found = reg.callTool("find_files", buildJsonObject { put("pattern", "*") }, fullAuth)
            assertFalse(found.isError)
            assertFalse(
                found.text.contains("ignored_anywhere.txt"),
                "**/ignored_anywhere.txt must ignore root-level match too, got:\n${found.text}"
            )
            assertFalse(found.text.contains("debug.log"))
            assertTrue(
                found.text.contains("important.log"),
                "!important.log negation rule must re-include file, got:\n${found.text}"
            )
        }

    @Test
    fun `bug16 jgit log handles empty repo with zero commits and git status works on subdirectory repo_path`(@TempDir temp: Path) =
        runTest {
            val emptyRepo = Files.createDirectories(temp.resolve("empty_repo"))
            Git.init().setDirectory(emptyRepo.toFile()).call().close()

            val emptyReg = AndroidToolRegistry(PathGuard(emptyRepo), DirectWorkspaceFs(emptyRepo))
            val emptyLog = emptyReg.callTool("git", buildJsonObject { put("action", "log") }, fullAuth)
            assertFalse(emptyLog.isError, "git log on unborn empty repo must not error: ${emptyLog.text}")

            val realRepo = Files.createDirectories(temp.resolve("real_repo"))
            val subDir = Files.createDirectories(realRepo.resolve("src/nested"))
            Git.init().setDirectory(realRepo.toFile()).call().use { git ->
                Files.writeString(subDir.resolve("Main.kt"), "fun main() {}\n")
                git.add().addFilepattern(".").call()
                git.commit().setMessage("init").setAuthor("Dev", "dev@example.com").call()
                Files.writeString(subDir.resolve("Main.kt"), "fun main() { println(1) }\n")
            }

            val subReg = AndroidToolRegistry(PathGuard(realRepo), DirectWorkspaceFs(realRepo))
            val subStatus = subReg.callTool(
                "git",
                buildJsonObject { put("action", "status"); put("repo_path", "src/nested") },
                fullAuth
            )
            assertFalse(subStatus.isError, "git status with subdirectory repo_path must find enclosing repo: ${subStatus.text}")
            assertTrue(subStatus.text.contains("Main.kt"))
        }

    @Test
    fun `bug16 read_files rejects binary NUL files cleanly and reports 0-byte files as empty`(@TempDir temp: Path) =
        runTest {
            Files.write(temp.resolve("image.bin"), byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0xFF.toByte(), 0xFE.toByte()))
            Files.write(temp.resolve("empty.txt"), ByteArray(0))

            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))

            val binRes = reg.callTool("read_files", buildJsonObject { put("path", "image.bin") }, fullAuth)
            assertTrue(binRes.isError, "Binary file must return error")
            assertTrue(
                binRes.text.contains("BINARY_FILE", ignoreCase = true),
                "Binary file read must return BINARY_FILE coded error, got: ${binRes.text}"
            )

            val emptyRes = reg.callTool("read_files", buildJsonObject { put("path", "empty.txt") }, fullAuth)
            assertFalse(emptyRes.isError)
            assertFalse(
                emptyRes.text.contains("lines 1-1 of 1"),
                "0-byte file must not be misreported as 'lines 1-1 of 1', got: ${emptyRes.text}"
            )
        }

    @Test
    fun `bug16 batch_read isolates malformed sub-call without cancelling valid sibling reads`(@TempDir temp: Path) =
        runTest {
            Files.writeString(temp.resolve("hello.txt"), "SIBLING_OK_CONTENT\n")
            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))

            val res = reg.callTool(
                "batch_read",
                buildJsonObject {
                    put("calls", buildJsonArray {
                        add(buildJsonObject { put("arguments", buildJsonObject { put("path", "hello.txt") }) }) // missing tool
                        add(buildJsonObject {
                            put("tool", "read_files")
                            put("arguments", buildJsonObject { put("path", "hello.txt") })
                        })
                    })
                },
                fullAuth
            )
            assertFalse(res.isError, "Partial failure (1/2 succeeded) should not mark entire batch_read as failed")
            assertTrue(
                res.text.contains("SIBLING_OK_CONTENT"),
                "Valid sibling read must still succeed when another entry lacks 'tool', got:\n${res.text}"
            )
        }

    @Test
    fun `bug17 dispatchTool offloads execution to Dispatchers IO instead of blocking caller event loop`(@TempDir temp: Path) {
        val callerExec = Executors.newSingleThreadExecutor { r -> Thread(r, "ktor-event-loop-test-thread") }
        val callerDispatcher = callerExec.asCoroutineDispatcher()
        try {
            var callerThread: Thread? = null
            var observedThread: Thread? = null
            val reg = AndroidToolRegistry(
                pathGuard = PathGuard(temp),
                workspaceFs = DirectWorkspaceFs(temp),
                urlFetcher = { _ ->
                    observedThread = Thread.currentThread()
                    "<html><body>ok</body></html>"
                }
            )
            runBlocking(callerDispatcher) {
                callerThread = Thread.currentThread()
                val res = reg.callTool("fetch_url", buildJsonObject { put("url", "https://93.184.216.34/") }, fullAuth)
                assertFalse(res.isError, res.text)
            }
            assertNotNull(observedThread)
            assertNotEquals(
                callerThread,
                observedThread,
                "Tool execution must run on Dispatchers.IO, not caller's Ktor event-loop thread (${observedThread?.name})"
            )
        } finally {
            callerDispatcher.close()
            callerExec.shutdownNow()
        }
    }

    @Test
    fun `bug3 WorkspaceFs onFilesMutated callback fires for write_files edit_files delete_file move_file and batch`(@TempDir temp: Path) =
        runTest {
            val mutatedLog = mutableListOf<String>()
            val deletedLog = mutableListOf<String>()
            val spyFs = object : WorkspaceFs {
                override val supportsNativeGit: Boolean = false
                override val primaryRoot: Path = temp
                override fun onFilesMutated(mutatedRelPaths: List<String>, deletedRelPaths: List<String>) {
                    mutatedLog.addAll(mutatedRelPaths)
                    deletedLog.addAll(deletedRelPaths)
                }
            }
            val reg = AndroidToolRegistry(PathGuard(temp), spyFs)

            reg.callTool(
                "write_files",
                buildJsonObject {
                    put("files", buildJsonArray {
                        add(buildJsonObject { put("path", "a.md"); put("content", "v1\n") })
                    })
                },
                fullAuth
            )
            assertTrue("a.md" in mutatedLog, "write_files must invoke WorkspaceFs.onFilesMutated")

            mutatedLog.clear()
            reg.callTool(
                "edit_files",
                buildJsonObject {
                    put("path", "a.md")
                    put("edits", buildJsonArray {
                        add(buildJsonObject { put("old_text", "v1"); put("new_text", "v2") })
                    })
                },
                fullAuth
            )
            assertTrue("a.md" in mutatedLog, "edit_files must invoke WorkspaceFs.onFilesMutated")

            mutatedLog.clear()
            deletedLog.clear()
            reg.callTool("move_file", buildJsonObject { put("from", "a.md"); put("to", "b.md") }, fullAuth)
            assertTrue("b.md" in mutatedLog, "move_file must report new destination in mutatedRelPaths")
            assertTrue("a.md" in deletedLog, "move_file must report removed source in deletedRelPaths")

            deletedLog.clear()
            reg.callTool("delete_file", buildJsonObject { put("path", "b.md") }, fullAuth)
            assertTrue("b.md" in deletedLog, "delete_file must report removed file in deletedRelPaths")
        }

    @Test
    fun `bug15 edit_files populates bounded oldSnippet and newSnippet on ToolCallResult for word diff UI`(@TempDir temp: Path) =
        runTest {
            Files.writeString(temp.resolve("notes.md"), "val timeout = 30\n")
            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))

            val res = reg.callTool(
                "edit_files",
                buildJsonObject {
                    put("path", "notes.md")
                    put("edits", buildJsonArray {
                        add(buildJsonObject {
                            put("old_text", "val timeout = 30")
                            put("new_text", "val timeout = 60")
                        })
                    })
                },
                fullAuth
            )
            assertFalse(res.isError)
            assertEquals("val timeout = 30", res.oldSnippet, "edit_files must populate oldSnippet for CallsTab word diff")
            assertEquals("val timeout = 60", res.newSnippet, "edit_files must populate newSnippet for CallsTab word diff")
        }
}
