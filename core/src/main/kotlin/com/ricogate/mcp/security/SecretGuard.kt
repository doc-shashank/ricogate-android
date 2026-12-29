package com.ricogate.mcp.security

object SecretGuard {
    private val SAFE_SECRET_ALLOWLIST = setOf(
        ".env.example",
        ".env.sample",
        ".env.template",
        ".env.dist",
        ".env.defaults",
        ".env.schema"
    )

    private val SENSITIVE_EXTS = setOf(
        ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx"
    )

    private val SENSITIVE_BASENAMES = setOf(
        "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa",
        ".npmrc", ".pypirc", ".netrc", ".htpasswd", ".pgpass",
        "master.key", "credentials.yml.enc"
    )

    private fun normalizeSegments(relPosix: String): List<String> =
        relPosix
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() }
            .map { seg ->
                seg.substringBefore(':')
                    .lowercase()
                    .trimEnd('.', ' ')
            }

    fun isSensitiveRelPath(relPosix: String): Boolean {
        val segs = normalizeSegments(relPosix)
        if (segs.isEmpty()) return false
        val base = segs.last()
        if (base in SAFE_SECRET_ALLOWLIST || base.endsWith(".pub")) return false
        if (".ssh" in segs) return true
        for (i in 0 until segs.size - 1) {
            if (segs[i] == ".aws" && segs[i + 1] == "credentials") return true
        }
        if (base in SENSITIVE_BASENAMES) return true
        if (base == ".env" || base.startsWith(".env.")) return true
        val dotIdx = base.lastIndexOf('.')
        if (dotIdx >= 0) {
            val ext = base.substring(dotIdx)
            if (ext in SENSITIVE_EXTS) return true
        }
        return false
    }

    fun hasGitInternalSegment(relPosix: String): Boolean {
        val segs = relPosix
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() }
        for (seg in segs) {
            val norm = seg.substringBefore(':')
                .lowercase()
                .trimEnd('.', ' ')
            if (norm == ".git" || norm == ".gitmodules" || norm == ".gitattributes") {
                return true
            }
        }
        return false
    }
}
