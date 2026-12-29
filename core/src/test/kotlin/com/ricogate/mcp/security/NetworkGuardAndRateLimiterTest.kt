package com.ricogate.mcp.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetworkGuardAndRateLimiterTest {

    @Test
    fun `isPrivateIpv4 catches loopback RFC1918 link-local CGNAT Tailscale and multicast`() {
        val blocked = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "100.127.255.254",
            "0.0.0.0",
            "224.0.0.1",
            "240.0.0.1"
        )
        for (ip in blocked) {
            assertTrue(NetworkGuard.isPrivateIpv4(ip), "Expected private IPv4: $ip")
        }

        val publicIps = listOf("8.8.8.8", "1.1.1.1", "93.184.216.34", "172.32.0.1", "100.128.0.1")
        for (ip in publicIps) {
            assertFalse(NetworkGuard.isPrivateIpv4(ip), "Expected public IPv4: $ip")
        }
    }

    @Test
    fun `isPrivateIpv6 catches loopback ULA link-local multicast and IPv4-mapped private addresses`() {
        val blocked = listOf(
            "::1",
            "::",
            "fc00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "ff02::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.5",
            "::ffff:100.64.0.10",
            "64:ff9b::192.168.1.1"
        )
        for (ip in blocked) {
            assertTrue(NetworkGuard.isPrivateIpv6(ip), "Expected private IPv6: $ip")
        }
        assertFalse(NetworkGuard.isPrivateIpv6("2606:4700:4700::1111"))
    }

    @Test
    fun `validateFetchUrl enforces https rejects credentials and blocks private DNS answers`() {
        assertEquals(
            "SSRF_BLOCKED",
            assertThrows(CodedError::class.java) {
                NetworkGuard.validateFetchUrl("http://example.com/docs") { listOf("93.184.216.34") }
            }.code
        )
        assertEquals(
            "SSRF_BLOCKED",
            assertThrows(CodedError::class.java) {
                NetworkGuard.validateFetchUrl("https://user:pass@example.com/docs") { listOf("93.184.216.34") }
            }.code
        )
        assertEquals(
            "SSRF_BLOCKED",
            assertThrows(CodedError::class.java) {
                NetworkGuard.validateFetchUrl("https://localhost/admin") { listOf("127.0.0.1") }
            }.code
        )
        assertEquals(
            "SSRF_BLOCKED",
            assertThrows(CodedError::class.java) {
                NetworkGuard.validateFetchUrl("https://rebind.example.com/") { listOf("93.184.216.34", "100.64.1.2") }
            }.code
        )

        val uri = NetworkGuard.validateFetchUrl("https://developer.android.com/guide") { listOf("142.250.190.46") }
        assertEquals("https", uri.scheme)
        assertEquals("developer.android.com", uri.host)
    }

    @Test
    fun `sliding window rate limiter enforces both per-key and global caps with deterministic clock`() {
        var now = 1_000_000L
        val limiter = SlidingWindowRateLimiter(
            windowMs = 60_000L,
            maxPerKey = 2,
            maxGlobal = 3,
            nowMs = { now }
        )

        assertTrue(limiter.checkAndRecord("ip:1.1.1.1").allowed)
        assertTrue(limiter.checkAndRecord("ip:1.1.1.1").allowed)
        val perKeyBlocked = limiter.checkAndRecord("ip:1.1.1.1")
        assertFalse(perKeyBlocked.allowed)
        assertTrue(perKeyBlocked.retryAfterSeconds >= 1)

        assertTrue(limiter.checkAndRecord("ip:2.2.2.2").allowed)
        assertFalse(limiter.checkAndRecord("ip:3.3.3.3").allowed)

        now += 61_000L
        assertTrue(limiter.checkAndRecord("ip:1.1.1.1").allowed)
    }
}
