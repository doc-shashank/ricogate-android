package com.ricogate.mcp.security

import java.nio.file.Path

object OutputBudget {
    fun safePrefix(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end)
    }

    fun safeSuffix(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var start = text.length - maxChars
        if (start < text.length && Character.isLowSurrogate(text[start])) {
            start++
        }
        return text.substring(start)
    }

    fun redactAndBudget(
        text: String,
        secrets: List<String> = emptyList(),
        primaryRoot: Path? = null,
        extraRoots: Map<String, Path> = emptyMap(),
        maxChars: Int = 20_000
    ): String {
        var out = text

        // 1. Redact explicit secrets first (longest first)
        val sortedSecrets = secrets
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
        for (secret in sortedSecrets) {
            out = out.replace(secret, "[REDACTED]")
        }

        // 2. Redact host root paths (extra roots + primary root, longest first)
        val isWindows = System.getProperty("os.name", "").lowercase().contains("win")
        data class RootReplacement(val raw: String, val bareRepl: String, val sepRepl: String)

        val replacements = ArrayList<RootReplacement>()
        val seen = HashSet<String>()

        fun addPathVariants(path: Path?, bareRepl: String, sepRepl: String) {
            if (path == null) return
            val candidates = linkedSetOf(
                path.toString(),
                path.toAbsolutePath().normalize().toString(),
                PathGuard.resolveCanonicalPath(path).toString()
            )
            for (base in candidates) {
                if (base.isEmpty()) continue
                val variants = listOf(base, base.replace('\\', '/'), base.replace('/', '\\'))
                for (v in variants) {
                    val key = if (isWindows) v.lowercase() else v
                    if (seen.add(key)) {
                        replacements.add(RootReplacement(v, bareRepl, sepRepl))
                    }
                }
            }
        }

        for ((alias, rootPath) in extraRoots) {
            val cleanAlias = alias.trim()
            if (cleanAlias.isEmpty()) continue
            addPathVariants(rootPath, "@$cleanAlias", "@$cleanAlias/")
        }
        addPathVariants(primaryRoot, ".", "")

        replacements.sortByDescending { it.raw.length }
        val regexOptions = if (isWindows) setOf(RegexOption.IGNORE_CASE) else emptySet()
        for (entry in replacements) {
            val escaped = Regex.escape(entry.raw)
            out = Regex("$escaped[\\\\/]+", regexOptions).replace(out, Regex.escapeReplacement(entry.sepRepl))
            out = Regex(escaped, regexOptions).replace(out, Regex.escapeReplacement(entry.bareRepl))
        }

        // 3. Apply character budget safely without splitting UTF-16 surrogates
        if (maxChars <= 0) return ""
        if (out.length <= maxChars) return out
        val markerOverhead = 64
        if (maxChars <= markerOverhead + 20) {
            return safePrefix(out, maxChars)
        }
        val headBudget = (maxChars * 0.3).toInt().coerceAtLeast(16)
        val tailBudget = (maxChars - headBudget - markerOverhead).coerceAtLeast(16)
        val head = safePrefix(out, headBudget)
        val tail = safeSuffix(out, tailBudget)
        val omitted = (out.length - head.length - tail.length).coerceAtLeast(0)
        val combined = "$head\n\n[... omitted $omitted chars ...]\n\n$tail"
        return if (combined.length <= maxChars) combined else safePrefix(out, maxChars)
    }
}
