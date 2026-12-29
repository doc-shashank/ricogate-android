package com.ricogate.mcp.security

import java.net.URI
import kotlin.math.ceil

object NetworkGuard {
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val IPV6_V4_TAIL = Regex(":(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})$")
    private val HEX_GROUP = Regex("^[0-9a-f]{1,4}$")

    fun isLiteralIp(hostname: String): Boolean {
        val h = hostname.trim().lowercase().removePrefix("[").removeSuffix("]")
        return IPV4_REGEX.matches(h) || ':' in h
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val m = IPV4_REGEX.matchEntire(ip.trim()) ?: return false
        val a = m.groupValues[1].toInt()
        val b = m.groupValues[2].toInt()
        val c = m.groupValues[3].toInt()
        val d = m.groupValues[4].toInt()
        if (a > 255 || b > 255 || c > 255 || d > 255) return true
        if (a == 0 || a == 10 || a == 127) return true
        if (a == 100 && b in 64..127) return true       // CGNAT / Tailscale 100.64.0.0/10
        if (a == 169 && b == 254) return true            // link-local
        if (a == 172 && b in 16..31) return true         // RFC1918
        if (a == 192 && b == 0 && (c == 0 || c == 2)) return true
        if (a == 192 && b == 168) return true            // RFC1918
        if (a == 198 && (b == 18 || b == 19)) return true // benchmarking
        if (a == 198 && b == 51 && c == 100) return true
        if (a == 203 && b == 0 && c == 113) return true
        if (a >= 224) return true                        // multicast & reserved
        return false
    }

    private fun expandIpv6(ip: String): IntArray? {
        var s = ip.trim().lowercase().removePrefix("[").removeSuffix("]").substringBefore('%')
        val v4Match = IPV6_V4_TAIL.find(s)
        if (v4Match != null) {
            val parts = v4Match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return null
            val hi = ((parts[0] shl 8) or parts[1]).toString(16)
            val lo = ((parts[2] shl 8) or parts[3]).toString(16)
            s = s.substring(0, s.length - v4Match.groupValues[1].length) + "$hi:$lo"
        }
        val halves = s.split("::")
        if (halves.size > 2) return null
        val left = if (halves[0].isNotEmpty()) halves[0].split(':') else emptyList()
        val right = if (halves.size == 2 && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
        val missing = 8 - (left.size + right.size)
        if ((halves.size == 1 && missing != 0) || missing < 0) return null
        val groups = ArrayList<String>(8)
        groups.addAll(left)
        repeat(missing) { groups.add("0") }
        groups.addAll(right)
        if (groups.size != 8) return null
        val nums = IntArray(8)
        for (i in 0 until 8) {
            val g = groups[i]
            if (!HEX_GROUP.matches(g)) return null
            nums[i] = g.toInt(16)
        }
        return nums
    }

    fun isPrivateIpv6(ip: String): Boolean {
        val g = expandIpv6(ip) ?: return true // fail closed on unparseable IPv6
        val allZeroPrefix = g[0] == 0 && g[1] == 0 && g[2] == 0 && g[3] == 0 && g[4] == 0
        if (allZeroPrefix && g[5] == 0 && g[6] == 0 && (g[7] == 0 || g[7] == 1)) return true
        if (allZeroPrefix && (g[5] == 0xffff || g[5] == 0)) {
            val ipv4 = "${g[6] shr 8}.${g[6] and 0xff}.${g[7] shr 8}.${g[7] and 0xff}"
            return isPrivateIpv4(ipv4)
        }
        // NAT64 well-known prefix 64:ff9b::/96
        if (g[0] == 0x0064 && g[1] == 0xff9b && g[2] == 0 && g[3] == 0 && g[4] == 0 && g[5] == 0) {
            val ipv4 = "${g[6] shr 8}.${g[6] and 0xff}.${g[7] shr 8}.${g[7] and 0xff}"
            return isPrivateIpv4(ipv4)
        }
        if ((g[0] and 0xfe00) == 0xfc00) return true // ULA fc00::/7
        if ((g[0] and 0xffc0) == 0xfe80) return true // link-local fe80::/10
        if ((g[0] and 0xffc0) == 0xfec0) return true // deprecated site-local fec0::/10
        if ((g[0] and 0xff00) == 0xff00) return true // multicast ff00::/8
        if (g[0] == 0x2001 && g[1] == 0x0db8) return true // documentation 2001:db8::/32
        return false
    }

    fun isPrivateHost(hostname: String): Boolean {
        val h = hostname.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (h.isEmpty() || h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) {
            return true
        }
        if (IPV4_REGEX.matches(h)) return isPrivateIpv4(h)
        if (':' in h) return isPrivateIpv6(h)
        return false
    }

    fun validateFetchUrlWithIps(
        rawUrl: String,
        dnsResolver: (String) -> List<String> = { emptyList() }
    ): Pair<URI, List<String>> {
        val uri = try {
            URI(rawUrl.trim())
        } catch (e: Exception) {
            throw CodedError("SSRF_BLOCKED", "Invalid URL: $rawUrl", cause = e)
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw CodedError("SSRF_BLOCKED", "Only public https:// URLs are allowed")
        }
        if (!uri.userInfo.isNullOrEmpty() || !uri.rawUserInfo.isNullOrEmpty()) {
            throw CodedError("SSRF_BLOCKED", "Credentials in URL are not allowed")
        }
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) {
            throw CodedError("SSRF_BLOCKED", "URL host is missing")
        }
        if (isPrivateHost(host)) {
            throw CodedError("SSRF_BLOCKED", "Private or loopback host blocked: $host")
        }
        val cleanHost = host.removePrefix("[").removeSuffix("]")
        val resolvedIps = if (isLiteralIp(cleanHost)) {
            listOf(cleanHost)
        } else {
            val rawIps = try {
                dnsResolver(cleanHost)
            } catch (e: Exception) {
                throw CodedError("DNS_LOOKUP_FAILED", "DNS resolution failed for $cleanHost", cause = e)
            }
            val cleaned = rawIps.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleaned.isEmpty()) {
                throw CodedError("DNS_LOOKUP_FAILED", "DNS lookup returned no addresses for $cleanHost")
            }
            cleaned
        }
        for (ip in resolvedIps) {
            if (isPrivateHost(ip)) {
                throw CodedError("SSRF_BLOCKED", "Resolved private/internal IP blocked for $host ($ip)")
            }
        }
        return uri to resolvedIps
    }

    fun validateFetchUrl(
        rawUrl: String,
        dnsResolver: (String) -> List<String> = { emptyList() }
    ): URI = validateFetchUrlWithIps(rawUrl, dnsResolver).first

    fun resolveAndValidateRedirect(
        currentUri: URI,
        locationHeader: String,
        dnsResolver: (String) -> List<String> = { emptyList() }
    ): URI {
        val loc = locationHeader.trim()
        if (loc.isEmpty()) {
            throw CodedError("SSRF_BLOCKED", "Empty redirect Location header")
        }
        val nextUri = try {
            currentUri.resolve(loc)
        } catch (e: Exception) {
            throw CodedError("SSRF_BLOCKED", "Invalid redirect Location: $loc", cause = e)
        }
        return validateFetchUrl(nextUri.toString(), dnsResolver)
    }
}

data class RateLimitDecision(
    val allowed: Boolean,
    val retryAfterSeconds: Int = 0
)

class SlidingWindowRateLimiter(
    private val windowMs: Long = 60_000L,
    private val maxPerKey: Int = 20,
    private val maxGlobal: Int = 60,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val buckets = LinkedHashMap<String, ArrayDeque<Long>>()
    private val globalHits = ArrayDeque<Long>()

    private fun prune(deque: ArrayDeque<Long>, cutoff: Long) {
        while (deque.isNotEmpty() && deque.first() <= cutoff) {
            deque.removeFirst()
        }
    }

    private fun retryAfterFor(deque: ArrayDeque<Long>?, now: Long, limit: Int): Int {
        if (deque == null || limit <= 0 || deque.size < limit) return 0
        val oldestRelevant = deque[deque.size - limit]
        val waitMs = (oldestRelevant + windowMs) - now
        return ceil(waitMs / 1000.0).toInt().coerceAtLeast(1)
    }

    @Synchronized
    fun checkAndRecord(key: String): RateLimitDecision {
        val k = key.ifEmpty { "unknown" }
        val now = nowMs()
        val cutoff = now - windowMs

        prune(globalHits, cutoff)
        val existing = buckets[k]
        if (existing != null) {
            prune(existing, cutoff)
            if (existing.isEmpty()) buckets.remove(k)
        }

        val keyRetry = retryAfterFor(buckets[k], now, maxPerKey)
        val globalRetry = retryAfterFor(globalHits, now, maxGlobal)
        val retry = maxOf(keyRetry, globalRetry)
        if (retry > 0) {
            return RateLimitDecision(allowed = false, retryAfterSeconds = retry)
        }

        val bucket = buckets.getOrPut(k) { ArrayDeque() }
        bucket.addLast(now)
        globalHits.addLast(now)
        return RateLimitDecision(allowed = true, retryAfterSeconds = 0)
    }
}
