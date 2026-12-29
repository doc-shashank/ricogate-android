package com.ricogate.mcp.auth

data class ScopeParseResult(
    val ok: Boolean,
    val canonicalScope: String,
    val scopes: Set<String>,
    val invalid: List<String> = emptyList()
)

object McpScopes {
    val SUPPORTED_SCOPES: List<String> = listOf("mcp", "mcp:read", "mcp:write", "mcp:shell")
    private val SUPPORTED_SET: Set<String> = SUPPORTED_SCOPES.toSet()

    fun parseScopes(rawScope: String?): ScopeParseResult {
        val trimmed = rawScope?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ScopeParseResult(
                ok = true,
                canonicalScope = "mcp",
                scopes = setOf("mcp")
            )
        }
        val parts = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val valid = LinkedHashSet<String>()
        val invalid = ArrayList<String>()
        for (p in parts) {
            if (p in SUPPORTED_SET) valid.add(p) else invalid.add(p)
        }
        if (invalid.isNotEmpty()) {
            return ScopeParseResult(
                ok = false,
                canonicalScope = "",
                scopes = emptySet(),
                invalid = invalid
            )
        }
        val ordered = SUPPORTED_SCOPES.filter { it in valid }
        return ScopeParseResult(
            ok = true,
            canonicalScope = ordered.joinToString(" "),
            scopes = ordered.toSet()
        )
    }

    private fun expandCapabilities(scopes: Set<String>): Set<String> {
        val caps = HashSet<String>()
        if ("mcp" in scopes) {
            caps.add("read")
            caps.add("write")
            caps.add("shell")
        }
        if ("mcp:read" in scopes) {
            caps.add("read")
        }
        if ("mcp:write" in scopes) {
            caps.add("read")
            caps.add("write")
        }
        if ("mcp:shell" in scopes) {
            caps.add("shell")
        }
        return caps
    }

    fun scopeAllowsRead(scopes: Set<String>): Boolean = "read" in expandCapabilities(scopes)

    fun scopeAllowsWrite(scopes: Set<String>): Boolean = "write" in expandCapabilities(scopes)

    fun scopeAllowsShell(scopes: Set<String>): Boolean = "shell" in expandCapabilities(scopes)

    fun isScopeSubset(requested: Set<String>, granted: Set<String>): Boolean {
        val reqCaps = expandCapabilities(requested)
        val grantedCaps = expandCapabilities(granted)
        return reqCaps.all { it in grantedCaps }
    }
}
