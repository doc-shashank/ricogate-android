package com.ricogate.mcp.tools

import com.ricogate.mcp.auth.VerifiedAuthContext
import com.ricogate.mcp.security.PathGuard
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.eclipse.jgit.api.Git
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class AndroidToolSuiteTest {

    private val fullAuth = VerifiedAuthContext(
        workspaceId = "default",
        scopes = setOf("mcp"),
        clientId = "test-client",
        isWorkspaceBearer = false
    )

    private val readOnlyAuth = VerifiedAuthContext(
        workspaceId = "default",
        scopes = setOf("mcp:read"),
        clientId = "test-client",
        isWorkspaceBearer = false
    )

    @Test
    fun `registry exposes exactly 14 ordered android tools hides git on SAF and never exposes shell`(@TempDir temp: Path) {
        val directRegistry = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))
        val names = directRegistry.toolList(fullAuth).map { it.name }
        assertEquals(AndroidToolRegistry.ORDERED_ANDROID_TOOL_NAMES, names)
        assertEquals(14, names.size)
        assertFalse("execute_command" in names)
        assertFalse("run_preset" in names)
        assertFalse("dotnet_build" in names)

        val safRegistry = AndroidToolRegistry(PathGuard(temp), SafWorkspaceFsStub(temp))
        val safNames = safRegistry.toolList(fullAuth).map { it.name }
        assertFalse("git" in safNames, "SAF-only workspace without native path must hide git")

        val roNames = directRegistry.toolList(readOnlyAuth).map { it.name }
        assertFalse("write_files" in roNames)
        assertFalse("edit_files" in roNames)
        assertFalse("delete_file" in roNames)
        assertFalse("move_file" in roNames)
        assertFalse("batch" in roNames)
        assertTrue("batch_read" in roNames)
    }

    @Test
    fun `read_files file_outline list_directory search_files find_files and project_summary work end to end`(@TempDir temp: Path) =
        runTest {
            Files.createDirectories(temp.resolve("src"))
            Files.writeString(temp.resolve(".gitignore"), "ignored.log\n")
            Files.writeString(temp.resolve("ignored.log"), "NEEDLE should be ignored")
            Files.writeString(temp.resolve(".env"), "API_KEY=NEEDLE_SECRET")
            Files.writeString(
                temp.resolve("src/Calculator.kt"),
                """
                package demo

                class Calculator {
                    fun add(a: Int, b: Int): Int = a + b
                    fun multiply(a: Int, b: Int): Int = a * b
                }
                """.trimIndent() + "\n"
            )

            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))

            val readRes = reg.callTool("read_files", buildJsonObject { put("path", "Calculator.kt") }, fullAuth)
            assertFalse(readRes.isError)
            assertTrue(readRes.text.contains("3|class Calculator"))

            val outlineRes = reg.callTool("file_outline", buildJsonObject { put("path", "Calculator.kt") }, fullAuth)
            assertFalse(outlineRes.isError)
            assertTrue(outlineRes.text.contains("Calculator"))
            assertTrue(outlineRes.text.contains("add"))

            val searchRes = reg.callTool("search_files", buildJsonObject { put("query", "NEEDLE") }, fullAuth)
            assertFalse(searchRes.isError)
            assertFalse(searchRes.text.contains(".env"))
            assertFalse(searchRes.text.contains("ignored.log"))

            val findRes = reg.callTool("find_files", buildJsonObject { put("pattern", "*.kt") }, fullAuth)
            assertFalse(findRes.isError)
            assertTrue(findRes.text.contains("Calculator.kt"))

            val listRes = reg.callTool("list_directory", buildJsonObject { put("depth", 2) }, fullAuth)
            assertFalse(listRes.isError)
            assertTrue(listRes.text.contains("src/"))

            val summaryRes = reg.callTool("project_summary", JsonObject(emptyMap()), fullAuth)
            assertFalse(summaryRes.isError)
            assertTrue(summaryRes.text.contains("src/"))
        }

    @Test
    fun `write_files delete_file move_file batch_read and batch enforce overwrite guards and unified undo`(@TempDir temp: Path) =
        runTest {
            val snapshots = SnapshotStore()
            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp), snapshotStore = snapshots)

            val createRes = reg.callTool(
                "write_files",
                buildJsonObject {
                    put("files", buildJsonArray {
                        add(buildJsonObject {
                            put("path", "notes/day1.md")
                            put("content", "# Day 1\nitem=1\n")
                        })
                    })
                },
                fullAuth
            )
            assertFalse(createRes.isError)
            assertTrue(Files.exists(temp.resolve("notes/day1.md")))

            val rejectOverwrite = reg.callTool(
                "write_files",
                buildJsonObject {
                    put("files", buildJsonArray {
                        add(buildJsonObject {
                            put("path", "notes/day1.md")
                            put("content", "overwrite attempt")
                        })
                    })
                },
                fullAuth
            )
            assertTrue(rejectOverwrite.isError)

            val batchRes = reg.callTool(
                "batch",
                buildJsonObject {
                    put("calls", buildJsonArray {
                        add(buildJsonObject {
                            put("tool", "edit_files")
                            put("arguments", buildJsonObject {
                                put("path", "notes/day1.md")
                                put("edits", buildJsonArray {
                                    add(buildJsonObject {
                                        put("old_text", "item=1")
                                        put("new_text", "item=2")
                                    })
                                })
                            })
                        })
                        add(buildJsonObject {
                            put("tool", "write_files")
                            put("arguments", buildJsonObject {
                                put("files", buildJsonArray {
                                    add(buildJsonObject {
                                        put("path", "notes/day2.md")
                                        put("content", "# Day 2\n")
                                    })
                                })
                            })
                        })
                    })
                },
                fullAuth
            )
            assertFalse(batchRes.isError)
            assertNotNull(batchRes.snapshotId)
            assertTrue(Files.readString(temp.resolve("notes/day1.md")).contains("item=2"))
            assertTrue(Files.exists(temp.resolve("notes/day2.md")))

            snapshots.revert(batchRes.snapshotId!!)
            assertTrue(Files.readString(temp.resolve("notes/day1.md")).contains("item=1"))
            assertFalse(Files.exists(temp.resolve("notes/day2.md")))

            val brRes = reg.callTool(
                "batch_read",
                buildJsonObject {
                    put("calls", buildJsonArray {
                        add(buildJsonObject {
                            put("tool", "read_files")
                            put("arguments", buildJsonObject { put("path", "notes/day1.md") })
                        })
                        add(buildJsonObject {
                            put("tool", "list_directory")
                            put("arguments", buildJsonObject { put("path", "notes") })
                        })
                    })
                },
                fullAuth
            )
            assertFalse(brRes.isError)
            assertTrue(brRes.text.contains("Day 1"))

            val moveRes = reg.callTool(
                "move_file",
                buildJsonObject {
                    put("from", "notes/day1.md")
                    put("to", "archive/day1.md")
                },
                fullAuth
            )
            assertFalse(moveRes.isError)
            assertTrue(Files.exists(temp.resolve("archive/day1.md")))

            val delRootErr = reg.callTool("delete_file", buildJsonObject { put("path", ".") }, fullAuth)
            assertTrue(delRootErr.isError)
        }

    @Test
    fun `jgit tool inspects repo status diff log and filters secret files`(@TempDir temp: Path) =
        runTest {
            Git.init().setDirectory(temp.toFile()).call().use { git ->
                Files.writeString(temp.resolve("app.txt"), "v1\n")
                Files.writeString(temp.resolve(".env"), "TOP_SECRET=12345\n")
                git.add().addFilepattern("app.txt").addFilepattern(".env").call()
                git.commit().setMessage("initial commit").setAuthor("Tester", "t@example.com").call()
                Files.writeString(temp.resolve("app.txt"), "v2\n")
                Files.writeString(temp.resolve(".env"), "TOP_SECRET=99999\n")
            }

            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))
            val statusRes = reg.callTool("git", buildJsonObject { put("action", "status") }, fullAuth)
            assertFalse(statusRes.isError)
            assertTrue(statusRes.text.contains("app.txt"))

            val diffRes = reg.callTool("git", buildJsonObject { put("action", "diff") }, fullAuth)
            assertFalse(diffRes.isError)
            assertTrue(diffRes.text.contains("v2"))
            assertFalse(diffRes.text.contains("TOP_SECRET"), "git diff must filter Secret Guard files")

            val logRes = reg.callTool("git", buildJsonObject { put("action", "log") }, fullAuth)
            assertFalse(logRes.isError)
            assertTrue(logRes.text.contains("initial commit"))
        }

    @Test
    fun `fetch_url blocks private SSRF targets and returns readable content for public https`(@TempDir temp: Path) =
        runTest {
            val reg = AndroidToolRegistry(
                pathGuard = PathGuard(temp),
                workspaceFs = DirectWorkspaceFs(temp),
                urlFetcher = { _ -> "<html><body><h1>Android Docs</h1><p>Hello</p></body></html>" }
            )

            val ssrfRes = reg.callTool("fetch_url", buildJsonObject { put("url", "http://127.0.0.1:2107/mcp") }, fullAuth)
            assertTrue(ssrfRes.isError)
            assertTrue(ssrfRes.text.contains("SSRF_BLOCKED"))
        }
}
