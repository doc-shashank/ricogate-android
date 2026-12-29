package com.ricogate.mcp.security

import com.ricogate.mcp.auth.VerifiedAuthContext
import com.ricogate.mcp.tools.AndroidToolRegistry
import com.ricogate.mcp.tools.DirectWorkspaceFs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class SecurityAndFetchBugfixRegressionTest {

    private val fullAuth = VerifiedAuthContext(
        workspaceId = "default",
        scopes = setOf("mcp"),
        clientId = "sec-test",
        isWorkspaceBearer = false
    )

    @Test
    fun `bugP5 secret guard blocks bare dotfile secret extensions like dot-pem and dot-key`() {
        assertTrue(SecretGuard.isSensitiveRelPath(".pem"), "Bare .pem must be blocked by Secret Guard")
        assertTrue(SecretGuard.isSensitiveRelPath("certs/.key"), "Bare .key inside subdirectory must be blocked")
        assertTrue(SecretGuard.isSensitiveRelPath(".p12"), "Bare .p12 must be blocked")
        assertFalse(SecretGuard.isSensitiveRelPath(".env.example"), "Allowlisted .env.example must remain allowed")
    }

    @Test
    fun `bug6 path guard protectSecretsProvider toggles Secret Guard live at runtime`(@TempDir temp: Path) {
        Files.writeString(temp.resolve(".env"), "API_KEY=live_toggle_test\n")
        var secretGuardOn = true
        val guard = PathGuard(
            primaryRoot = temp,
            protectSecrets = true,
            protectSecretsProvider = { secretGuardOn }
        )

        assertEquals("SECRET_BLOCKED", assertThrows(CodedError::class.java) { guard.resolve(".env") }.code)

        secretGuardOn = false
        assertFalse(guard.isSecretGuardEnabled(), "isSecretGuardEnabled() must reflect live protectSecretsProvider")
        val resolved = guard.resolve(".env")
        assertEquals(".env", resolved.relPath)

        secretGuardOn = true
        assertEquals("SECRET_BLOCKED", assertThrows(CodedError::class.java) { guard.resolve(".env") }.code)
    }

    @Test
    fun `bug6 search_files and find_files skip symlinks escaping jail or pointing to secret files`(@TempDir temp: Path) =
        runTest {
            val primary = Files.createDirectories(temp.resolve("proj"))
            val outside = temp.resolve("outside.txt")
            Files.writeString(outside, "OUTSIDE_JAIL_NEEDLE_999")
            val envFile = primary.resolve(".env")
            Files.writeString(envFile, "ENV_SECRET_NEEDLE_888")
            Files.writeString(primary.resolve("safe.txt"), "SAFE_CONTENT")

            val symOutside = primary.resolve("innocent_outside.txt")
            val symSecret = primary.resolve("innocent_secret.txt")
            val symlinksSupported = try {
                Files.createSymbolicLink(symOutside, outside)
                Files.createSymbolicLink(symSecret, envFile)
                true
            } catch (_: Exception) {
                false
            }
            assumeTrue(symlinksSupported, "OS user lacks symlink privilege")

            val reg = AndroidToolRegistry(PathGuard(primary), DirectWorkspaceFs(primary))

            val searchOutside = reg.callTool("search_files", buildJsonObject { put("query", "OUTSIDE_JAIL_NEEDLE_999") }, fullAuth)
            assertFalse(searchOutside.text.contains("OUTSIDE_JAIL_NEEDLE_999"), "search_files must not read symlinks escaping jail")

            val searchSecret = reg.callTool("search_files", buildJsonObject { put("query", "ENV_SECRET_NEEDLE_888") }, fullAuth)
            assertFalse(searchSecret.text.contains("ENV_SECRET_NEEDLE_888"), "search_files must not read symlinks targeting Secret Guard files")

            val findRes = reg.callTool("find_files", buildJsonObject { put("pattern", "*.txt") }, fullAuth)
            assertFalse(findRes.text.contains("innocent_outside.txt"), "find_files must exclude outside-jail symlinks")
            assertFalse(findRes.text.contains("innocent_secret.txt"), "find_files must exclude symlinks pointing to secrets")
        }

    @Test
    fun `bug6 move_file rejects moving a directory containing sensitive files or git internals`(@TempDir temp: Path) =
        runTest {
            val dirWithSecret = Files.createDirectories(temp.resolve("config_dir"))
            Files.writeString(dirWithSecret.resolve(".env"), "DB_PASS=secret\n")

            val dirWithGit = Files.createDirectories(temp.resolve("repo_dir/.git"))
            Files.writeString(dirWithGit.resolve("config"), "[core]\n")

            val reg = AndroidToolRegistry(PathGuard(temp), DirectWorkspaceFs(temp))

            val moveSecretDir = reg.callTool(
                "move_file",
                buildJsonObject { put("from", "config_dir"); put("to", "moved_config") },
                fullAuth
            )
            assertTrue(moveSecretDir.isError, "Moving directory containing .env must be rejected")
            assertTrue(Files.exists(dirWithSecret), "Directory containing .env must not be moved")

            val moveGitDir = reg.callTool(
                "move_file",
                buildJsonObject { put("from", "repo_dir"); put("to", "moved_repo") },
                fullAuth
            )
            assertTrue(moveGitDir.isError, "Moving directory containing .git internals must be rejected")
            assertTrue(Files.exists(temp.resolve("repo_dir")), "Directory containing .git must not be moved")
        }

    @Test
    fun `bug11 validateFetchUrl fails closed on empty DNS and resolveAndValidateRedirect blocks private redirects`() {
        val emptyDnsErr = assertThrows(CodedError::class.java) {
            NetworkGuard.validateFetchUrl("https://no-records.example.com/docs") { emptyList() }
        }
        assertTrue(
            emptyDnsErr.code == "DNS_LOOKUP_FAILED" || emptyDnsErr.code == "SSRF_BLOCKED",
            "Empty DNS resolution must fail closed, got ${emptyDnsErr.code}"
        )

        val current = URI("https://docs.example.com/v1/index.html")
        assertThrows(CodedError::class.java) {
            NetworkGuard.resolveAndValidateRedirect(current, "http://127.0.0.1:2107/mcp") { listOf("127.0.0.1") }
        }
        assertThrows(CodedError::class.java) {
            NetworkGuard.resolveAndValidateRedirect(current, "https://internal.example.com/secret") { listOf("10.0.0.5") }
        }
        val safeNext = NetworkGuard.resolveAndValidateRedirect(current, "/v2/guide.html") { listOf("93.184.216.34") }
        assertEquals("https://docs.example.com/v2/guide.html", safeNext.toString())
    }

    @Test
    fun `bug11 fetch_url decodes HTML entities preserves markdown headings and code blocks and supports offset pagination`(@TempDir temp: Path) =
        runTest {
            val html = """
                <html><body>
                <h1>API &amp; Guide</h1>
                <pre><code class="language-kotlin">val a = 1 &lt; 2</code></pre>
                <p>Body line with &quot;quotes&quot; and plenty of trailing documentation text 0123456789.</p>
                </body></html>
            """.trimIndent()
            val reg = AndroidToolRegistry(
                pathGuard = PathGuard(temp),
                workspaceFs = DirectWorkspaceFs(temp),
                urlFetcher = { html }
            )

            val full = reg.callTool(
                "fetch_url",
                buildJsonObject { put("url", "https://93.184.216.34/docs") },
                fullAuth
            )
            assertFalse(full.isError)
            assertTrue(full.text.contains("# API & Guide"), "Expected decoded markdown heading, got:\n${full.text}")
            assertTrue(full.text.contains("```kotlin"), "Expected fenced code block, got:\n${full.text}")
            assertTrue(full.text.contains("val a = 1 < 2"), "Expected decoded HTML entities in code, got:\n${full.text}")
            assertTrue(full.text.contains("\"quotes\""), "Expected decoded &quot; entity, got:\n${full.text}")

            val paged = reg.callTool(
                "fetch_url",
                buildJsonObject {
                    put("url", "https://93.184.216.34/docs")
                    put("offset", 15)
                    put("max_chars", 500)
                },
                fullAuth
            )
            assertFalse(paged.isError)
            assertFalse(
                paged.text.startsWith("# API & Guide"),
                "fetch_url must honor offset parameter for pagination, got:\n${paged.text}"
            )
        }

    @Test
    fun `bug13 secretsProvider redacts workspace secrets across read_files file_outline search_files and batch_read`(@TempDir temp: Path) =
        runTest {
            val bearerSecret = "rg_live_super_secret_token_987654"
            Files.writeString(
                temp.resolve("Leak.kt"),
                """
                class TokenHolder {
                    fun token_$bearerSecret() = "$bearerSecret"
                }
                """.trimIndent() + "\n"
            )
            val reg = AndroidToolRegistry(
                pathGuard = PathGuard(temp),
                workspaceFs = DirectWorkspaceFs(temp),
                secretsProvider = { listOf(bearerSecret) }
            )

            val readRes = reg.callTool("read_files", buildJsonObject { put("path", "Leak.kt") }, fullAuth)
            assertFalse(readRes.text.contains(bearerSecret), "read_files must redact active secrets")
            assertTrue(readRes.text.contains("[REDACTED]"))

            val outlineRes = reg.callTool("file_outline", buildJsonObject { put("path", "Leak.kt") }, fullAuth)
            assertFalse(outlineRes.text.contains(bearerSecret), "file_outline must redact active secrets")

            val searchRes = reg.callTool("search_files", buildJsonObject { put("query", "TokenHolder") }, fullAuth)
            assertFalse(searchRes.text.contains(bearerSecret), "search_files must redact active secrets")

            val batchReadRes = reg.callTool(
                "batch_read",
                buildJsonObject {
                    put("calls", buildJsonArray {
                        add(buildJsonObject {
                            put("tool", "read_files")
                            put("arguments", buildJsonObject { put("path", "Leak.kt") })
                        })
                    })
                },
                fullAuth
            )
            assertFalse(batchReadRes.text.contains(bearerSecret), "batch_read must redact active secrets")
        }

    @Test
    fun `bug13 search_files and find_files preserve @alias prefixes and redact extra root host paths`(@TempDir temp: Path) =
        runTest {
            val primary = Files.createDirectories(temp.resolve("primary"))
            val notes = Files.createDirectories(temp.resolve("external_notes"))
            Files.writeString(
                notes.resolve("todo.md"),
                "FINDME_ALIAS_NOTE located at ${notes.toAbsolutePath()}\n"
            )

            val guard = PathGuard(
                primaryRoot = primary,
                extraRoots = mapOf("notes" to MountedRoot("notes", notes, readOnly = false))
            )
            val reg = AndroidToolRegistry(guard, DirectWorkspaceFs(primary))

            val searchRes = reg.callTool(
                "search_files",
                buildJsonObject { put("query", "FINDME_ALIAS_NOTE"); put("path", "@notes") },
                fullAuth
            )
            assertFalse(searchRes.isError)
            assertTrue(
                searchRes.text.contains("@notes/todo.md"),
                "search_files on @notes must prefix results with @notes/, got:\n${searchRes.text}"
            )
            assertFalse(
                searchRes.text.contains(notes.toAbsolutePath().toString()),
                "search_files must redact extra root host path"
            )

            val findRes = reg.callTool(
                "find_files",
                buildJsonObject { put("pattern", "*.md"); put("path", "@notes") },
                fullAuth
            )
            assertFalse(findRes.isError)
            assertTrue(
                findRes.text.contains("@notes/todo.md"),
                "find_files on @notes must prefix results with @notes/, got:\n${findRes.text}"
            )
        }
}
