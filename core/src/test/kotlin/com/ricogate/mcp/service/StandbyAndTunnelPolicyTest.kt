package com.ricogate.mcp.service

import com.ricogate.mcp.security.CodedError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StandbyAndTunnelPolicyTest {

    @Test
    fun `standby watcher auto-pauses after idle timeout and resets on activity`() {
        var now = 100_000L
        var pausedCalls = 0
        val watcher = StandbyWatcher(
            idleTimeoutMs = 30_000L,
            nowMs = { now },
            onAutoPause = { pausedCalls++ }
        )

        watcher.markActive()
        assertFalse(watcher.isPaused)

        now += 20_000L
        assertFalse(watcher.evaluateIdle())
        assertEquals(0, pausedCalls)

        watcher.markActive()
        now += 20_000L
        assertFalse(watcher.evaluateIdle())

        now += 15_000L
        assertTrue(watcher.evaluateIdle())
        assertTrue(watcher.isPaused)
        assertEquals(1, pausedCalls)

        assertTrue(watcher.evaluateIdle())
        assertEquals(1, pausedCalls)
    }

    @Test
    fun `tunnel policy enforces ToS labels BYOA validation and port 443 guarantees`() {
        val tsnet = TunnelPolicy.describe(TunnelMode.TSNET_FUNNEL)
        assertFalse(tsnet.isDevOnly)
        assertTrue(tsnet.supportsSse)
        assertTrue(tsnet.usesPort443)

        val cfNamed = TunnelPolicy.describe(TunnelMode.CLOUDFLARE_NAMED)
        assertFalse(cfNamed.isDevOnly)
        assertTrue(cfNamed.supportsSse)
        assertTrue(cfNamed.usesPort443)

        val cfQuick = TunnelPolicy.describe(TunnelMode.CLOUDFLARE_QUICK_DEV)
        assertTrue(cfQuick.isDevOnly)
        assertFalse(cfQuick.supportsSse)
        assertTrue(cfQuick.label.contains("Dev", ignoreCase = true) || cfQuick.label.contains("Testing", ignoreCase = true))

        val err = assertThrows(CodedError::class.java) {
            TunnelPolicy.validateUserConfig(TunnelMode.CLOUDFLARE_NAMED, "   ")
        }
        assertEquals("VALIDATION_ERROR", err.code)
    }

    @Test
    fun `cloudflare retry-after extractor parses compound durations and seconds`() {
        assertEquals(90, TunnelPolicy.extractCloudflareRetryAfterSeconds("429 Too Many Requests retry-after: 1m30s"))
        assertEquals(45, TunnelPolicy.extractCloudflareRetryAfterSeconds("retrying in 45 seconds"))
        assertEquals(120, TunnelPolicy.extractCloudflareRetryAfterSeconds("error code: 1015 Retry-After: 120"))
    }
}
