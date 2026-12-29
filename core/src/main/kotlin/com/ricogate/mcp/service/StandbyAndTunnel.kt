package com.ricogate.mcp.service

import com.ricogate.mcp.security.CodedError

enum class TunnelMode {
    TSNET_FUNNEL,
    CLOUDFLARE_NAMED,
    CLOUDFLARE_QUICK_DEV
}

data class TunnelDescriptor(
    val mode: TunnelMode,
    val label: String,
    val isDevOnly: Boolean,
    val supportsSse: Boolean,
    val usesPort443: Boolean
)

object TunnelPolicy {
    private val COMPOUND_RETRY_RE = Regex(
        """(?i)(?:retry[- ]?after\s*[:=]\s*|retrying\s+in\s+)((?:\d+\s*(?:h|m(?!s)|s(?:econds?)?)\s*)+|\d+)"""
    )
    private val HOURS_RE = Regex("""(\d+)\s*h""", RegexOption.IGNORE_CASE)
    private val MINS_RE = Regex("""(\d+)\s*m(?!s)""", RegexOption.IGNORE_CASE)
    private val SECS_RE = Regex("""(\d+)\s*s""", RegexOption.IGNORE_CASE)
    private val PLAIN_INT_RE = Regex("""^\d+$""")

    fun describe(mode: TunnelMode): TunnelDescriptor = when (mode) {
        TunnelMode.TSNET_FUNNEL -> TunnelDescriptor(
            mode = TunnelMode.TSNET_FUNNEL,
            label = "Tailscale tsnet Funnel (BYO Account)",
            isDevOnly = false,
            supportsSse = true,
            usesPort443 = true
        )
        TunnelMode.CLOUDFLARE_NAMED -> TunnelDescriptor(
            mode = TunnelMode.CLOUDFLARE_NAMED,
            label = "Cloudflare Named Tunnel (BYO Account)",
            isDevOnly = false,
            supportsSse = true,
            usesPort443 = true
        )
        TunnelMode.CLOUDFLARE_QUICK_DEV -> TunnelDescriptor(
            mode = TunnelMode.CLOUDFLARE_QUICK_DEV,
            label = "Cloudflare Quick Tunnel (Dev / Testing Only)",
            isDevOnly = true,
            supportsSse = false,
            usesPort443 = true
        )
    }

    fun validateUserConfig(mode: TunnelMode, userTokenOrAuth: String?) {
        when (mode) {
            TunnelMode.CLOUDFLARE_NAMED -> {
                if (userTokenOrAuth.isNullOrBlank()) {
                    throw CodedError(
                        "VALIDATION_ERROR",
                        "Cloudflare Named Tunnel requires your own BYO tunnel token (never hardcoded)"
                    )
                }
            }
            TunnelMode.TSNET_FUNNEL -> {
                // Interactive BYO Tailscale login URL is supported when userTokenOrAuth is null;
                // if a user-provided auth key is passed, reject whitespace-only strings.
                if (userTokenOrAuth != null && userTokenOrAuth.isBlank()) {
                    throw CodedError(
                        "VALIDATION_ERROR",
                        "Tailscale auth key cannot be blank; leave unset for interactive BYO login"
                    )
                }
            }
            TunnelMode.CLOUDFLARE_QUICK_DEV -> {
                // Ephemeral dev/testing-only Quick Tunnel requires no account token
            }
        }
    }

    fun extractCloudflareRetryAfterSeconds(rawLog: String): Int? {
        val match = COMPOUND_RETRY_RE.find(rawLog) ?: return null
        val token = match.groupValues[1].trim()
        if (token.isEmpty()) return null
        if (PLAIN_INT_RE.matches(token)) {
            return token.toIntOrNull()?.coerceAtLeast(1)
        }
        var total = 0
        var matchedAny = false
        HOURS_RE.find(token)?.let {
            total += it.groupValues[1].toInt() * 3600
            matchedAny = true
        }
        MINS_RE.find(token)?.let {
            total += it.groupValues[1].toInt() * 60
            matchedAny = true
        }
        SECS_RE.find(token)?.let {
            total += it.groupValues[1].toInt()
            matchedAny = true
        }
        return if (matchedAny && total > 0) total else null
    }
}

class StandbyWatcher(
    private val idleTimeoutMs: Long = 30L * 60L * 1000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onAutoPause: () -> Unit = {}
) {
    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var lastActivityMs: Long = nowMs()

    val isPaused: Boolean
        get() = paused

    @Synchronized
    fun markActive() {
        lastActivityMs = nowMs()
        paused = false
    }

    @Synchronized
    fun evaluateIdle(): Boolean {
        if (paused) return true
        val elapsed = nowMs() - lastActivityMs
        if (elapsed >= idleTimeoutMs) {
            paused = true
            onAutoPause()
            return true
        }
        return false
    }
}
