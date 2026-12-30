package com.ricogate.mcp.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class PathGuardAndSecretGuardTest {

    @Test
    fun `secret guard blocks private keys env files and credential paths`() {
        val blocked = listOf(
            ".env",
            ".env.local",
            "config/.env.production",
            "certs/server.pem",
            "tls/private.key",
            "android/release.keystore",
            "vault/passwords.kdbx",
            ".ssh/id_ed25519",
            "keys/id_rsa",
            ".aws/credentials",
            ".npmrc",
            ".netrc",
            "dir/.env:stream",
            "dir/.env. "
        )
        for (p in blocked) {
            assertTrue(SecretGuard.isSensitiveRelPath(p), "Expected SecretGuard to block $p")
        }
    }

    @Test
    fun `secret guard allows safe templates and public keys`() {
        val allowed = listOf(
            ".env.example",
            ".env.sample",
            ".env.template",
            ".env.dist",
            "keys/id_ed25519.pub",
            "src/Main.kt",
            "README.md"
        )
        for (p in allowed) {
            assertFalse(SecretGuard.isSensitiveRelPath(p), "Expected SecretGuard to allow $p")
        }
    }

    @Test
    fun `git internal segment detection catches git config modules and attributes`() {
        assertTrue(SecretGuard.hasGitInternalSegment(".git/config"))
        assertTrue(SecretGuard.hasGitInternalSegment("sub/.git/hooks/pre-commit"))
        assertTrue(SecretGuard.hasGitInternalSegment(".gitmodules"))
        assertTrue(SecretGuard.hasGitInternalSegment(".gitattributes"))
        assertFalse(SecretGuard.hasGitInternalSegment(".gitignore"))
        assertFalse(SecretGuard.hasGitInternalSegment("src/git_helper.kt"))
    }

    @Test
    fun `path guard resolves primary and mounted alias roots`(@TempDir temp: Path) {
        val primary = Files.createDirectories(temp.resolve("primary"))
        val extra = Files.createDirectories(temp.resolve("notes"))
        Files.writeString(primary.resolve("hello.txt"), "hi")
        Files.writeString(extra.resolve("todo.md"), "- task")

        val guard = PathGuard(
            primaryRoot = primary,
            extraRoots = mapOf("notes" to MountedRoot("notes", extra, readOnly = false))
        )

        val p1 = guard.resolve("hello.txt")
        assertEquals("hello.txt", p1.relPath)
        assertEquals(null, p1.rootAlias)

        val p2 = guard.resolve("@notes/todo.md")
        assertEquals("@notes/todo.md", p2.relPath)
        assertEquals("notes", p2.rootAlias)
    }

    @Test
    fun `path guard rejects traversal outside jail and unknown aliases`(@TempDir temp: Path) {
        val primary = Files.createDirectories(temp.resolve("primary"))
        val outside = temp.resolve("outside.txt")
        Files.writeString(outside, "secret")

        val guard = PathGuard(primaryRoot = primary)

        val err1 = assertThrows(CodedError::class.java) {
            guard.resolve("../outside.txt")
        }
        assertEquals("OUTSIDE_JAIL", err1.code)

        val err2 = assertThrows(CodedError::class.java) {
            guard.resolve(outside.toAbsolutePath().toString())
        }
        assertEquals("OUTSIDE_JAIL", err2.code)

        val err3 = assertThrows(CodedError::class.java) {
            guard.resolve("@missing/file.txt")
        }
        assertEquals("INVALID_ALIAS", err3.code)
    }

    @Test
    fun `path guard enforces workspace and per-root read-only plus git write protection`(@TempDir temp: Path) {
        val primary = Files.createDirectories(temp.resolve("primary"))
        val readonlyExtra = Files.createDirectories(temp.resolve("docs"))

        val guard = PathGuard(
            primaryRoot = primary,
            extraRoots = mapOf("docs" to MountedRoot("docs", readonlyExtra, readOnly = true)),
            workspaceReadOnly = false
        )

        val roErr = assertThrows(CodedError::class.java) {
            guard.resolve("@docs/guide.md", requireWrite = true)
        }
        assertEquals("READ_ONLY", roErr.code)

        val gitErr = assertThrows(CodedError::class.java) {
            guard.resolve(".git/config", requireWrite = true)
        }
        assertEquals("GIT_PROTECTED", gitErr.code)

        val secretErr = assertThrows(CodedError::class.java) {
            guard.resolve(".env", requireWrite = false)
        }
        assertEquals("SECRET_BLOCKED", secretErr.code)
    }

    @Test
    fun `path guard blocks symlink and dangling symlink escapes when OS supports symlinks`(@TempDir temp: Path) {
        val primary = Files.createDirectories(temp.resolve("primary"))
        val outsideTarget = temp.resolve("outside-secret.txt")
        Files.writeString(outsideTarget, "nope")
        val danglingOutside = temp.resolve("nonexistent-outside.txt")

        val sym = primary.resolve("escape.txt")
        val danglingSym = primary.resolve("dangling.txt")
        val symlinksSupported = try {
            Files.createSymbolicLink(sym, outsideTarget)
            Files.createSymbolicLink(danglingSym, danglingOutside)
            true
        } catch (_: Exception) {
            false
        }
        assumeTrue(symlinksSupported, "OS user lacks symlink privilege")

        val guard = PathGuard(primaryRoot = primary)
        assertEquals("OUTSIDE_JAIL", assertThrows(CodedError::class.java) { guard.resolve("escape.txt") }.code)
        assertEquals(
            "OUTSIDE_JAIL",
            assertThrows(CodedError::class.java) { guard.resolve("dangling.txt", requireWrite = true) }.code
        )
    }

    @Test
    fun `output budget redacts secrets and host roots before budgeting without splitting surrogates`(@TempDir temp: Path) {
        val primary = Files.createDirectories(temp.resolve("proj"))
        val secret = "rg_live_secret_token_999"
        val raw = "Path: ${primary.toAbsolutePath()}/notes.md Token: $secret Emoji: \uD83D\uDE80\uD83D\uDE80\uD83D\uDE80"

        val redacted = OutputBudget.redactAndBudget(
            text = raw,
            secrets = listOf(secret),
            primaryRoot = primary,
            maxChars = 500
        )
        assertFalse(redacted.contains(secret), "Secret must be redacted")
        assertFalse(redacted.contains(primary.toAbsolutePath().toString()), "Host path must be redacted")

        val emojiText = "abc\uD83D\uDE80def" // rocket emoji is 2 UTF-16 code units at indices 3..4
        val sliced = OutputBudget.safePrefix(emojiText, 4)
        assertEquals("abc", sliced, "safePrefix must not leave an unpaired high surrogate")
        assertFalse(Character.isHighSurrogate(sliced.last()))
    }
}
