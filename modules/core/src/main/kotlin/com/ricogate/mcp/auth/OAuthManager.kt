package com.ricogate.mcp.auth

import com.ricogate.mcp.security.CodedError
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

@Serializable
data class ProtectedResourceMetadata(
    val resource: String,
    val resource_name: String,
    val authorization_servers: List<String>,
    val bearer_methods_supported: List<String>,
    val scopes_supported: List<String>
)

@Serializable
data class AuthServerMetadata(
    val issuer: String,
    val authorization_endpoint: String,
    val token_endpoint: String,
    val registration_endpoint: String,
    val scopes_supported: List<String>,
    val response_types_supported: List<String>,
    val grant_types_supported: List<String>,
    val code_challenge_methods_supported: List<String>,
    val token_endpoint_auth_methods_supported: List<String>,
    val authorization_response_iss_parameter_supported: Boolean
)

@Serializable
data class RegisteredClient(
    val clientId: String,
    val clientName: String,
    val redirectUris: List<String>,
    val workspaceId: String? = null,
    val tokenEndpointAuthMethod: String = "none"
)

enum class PendingAuthStatus {
    PENDING,
    APPROVED,
    DENIED
}

data class PendingAuthRequest(
    val reqId: String,
    val workspaceId: String,
    val clientId: String,
    val redirectUri: String,
    val scope: String,
    val state: String?,
    val codeChallenge: String,
    val verifyCode: String,
    val createdAtMs: Long,
    val status: PendingAuthStatus = PendingAuthStatus.PENDING,
    val authCode: String? = null,
    val oauthPrefix: String = "",
    val originBase: String = ""
)

data class CompletionRedirect(
    val redirectUrl: String,
    val status: PendingAuthStatus
)

data class TokenResponse(
    val accessToken: String,
    val tokenType: String = "Bearer",
    val expiresIn: Long = 86_400L,
    val refreshToken: String,
    val scope: String
)

data class VerifiedAuthContext(
    val workspaceId: String,
    val scopes: Set<String>,
    val clientId: String?,
    val isWorkspaceBearer: Boolean
)

@Serializable
private data class PersistedTokenRecord(
    val hash: String,
    val type: String,
    val workspaceId: String,
    val clientId: String,
    val scope: String,
    val expiresAtMs: Long,
    val linkedAccessHash: String? = null
)

@Serializable
private data class PersistedOAuthState(
    val version: Int = 1,
    val clients: List<RegisteredClient> = emptyList(),
    val tokens: List<PersistedTokenRecord> = emptyList()
)

class OAuthManager(
    private val version: String = "0.0.33",
    private val workspaceExists: (String) -> Boolean = { it == "default" },
    private val workspaceNameOf: (String) -> String = { "Default Workspace" },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onPendingRequestCreated: ((PendingAuthRequest) -> Unit)? = null,
    private val onStateChanged: (() -> Unit)? = null
) {
    private data class AuthCodeRecord(
        val code: String,
        val workspaceId: String,
        val clientId: String,
        val redirectUri: String,
        val scope: String,
        val codeChallenge: String,
        val expiresAtMs: Long
    )

    private data class TokenRecord(
        val hash: String,
        val type: String, // "access" | "refresh"
        val workspaceId: String,
        val clientId: String,
        val scope: String,
        val expiresAtMs: Long,
        val linkedAccessHash: String? = null
    )

    private val rng = SecureRandom()
    private val clients = LinkedHashMap<String, RegisteredClient>()
    private val pendingRequests = LinkedHashMap<String, PendingAuthRequest>()
    private val authCodes = LinkedHashMap<String, AuthCodeRecord>()
    private val tokens = LinkedHashMap<String, TokenRecord>()

    private val stateJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private fun normalizeWs(raw: String?): String {
        val clean = raw?.trim().orEmpty()
        return if (clean.isEmpty() || clean == "ws_default") "default" else clean
    }

    private fun routeSegmentFor(workspaceId: String): String {
        val norm = normalizeWs(workspaceId)
        return if (norm == "default") "ws_default" else norm
    }

    private fun randomHex(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        rng.nextBytes(bytes)
        val sb = StringBuilder(numBytes * 2)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun generateVerifyCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val bytes = ByteArray(6)
        rng.nextBytes(bytes)
        return buildString(6) {
            for (b in bytes) {
                append(alphabet[(b.toInt() and 0xFF) % alphabet.length])
            }
        }
    }

    private fun isLoopbackHost(host: String?): Boolean {
        val h = host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
        return h == "127.0.0.1" || h == "localhost" || h == "::1"
    }

    private fun isValidRedirectUri(raw: String): Boolean {
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            return false
        }
        if (uri.fragment != null || uri.userInfo != null) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "https") return !uri.host.isNullOrBlank()
        if (scheme == "http") return isLoopbackHost(uri.host)
        return false
    }

    private fun redirectUriMatches(registered: String, candidate: String): Boolean {
        if (registered == candidate) return true
        return try {
            val a = URI(registered)
            val b = URI(candidate)
            if (!a.scheme.equals("http", ignoreCase = true) || !b.scheme.equals("http", ignoreCase = true)) {
                return false
            }
            if (!isLoopbackHost(a.host) || !a.host.equals(b.host, ignoreCase = true)) {
                return false
            }
            a.rawPath == b.rawPath && a.rawQuery == b.rawQuery && b.fragment == null && b.userInfo == null
        } catch (_: Exception) {
            false
        }
    }

    private fun encodeQueryParam(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8.name()).replace("+", "%20")

    fun protectedResourceMetadata(baseUrl: String, suffix: String): ProtectedResourceMetadata {
        val base = baseUrl.trimEnd('/')
        val cleanSuffix = when {
            suffix.isEmpty() -> ""
            suffix.startsWith("/") -> suffix
            else -> "/$suffix"
        }
        val match = WS_SUFFIX_REGEX.matchEntire(cleanSuffix)
        val wsId = if (match != null) normalizeWs(match.groupValues[1]) else "default"
        if (!workspaceExists(wsId)) {
            throw CodedError("NOT_FOUND", "Workspace not found: $wsId")
        }
        val authServer = if (match != null) {
            "$base/w/${match.groupValues[1]}"
        } else {
            base
        }
        val wsName = workspaceNameOf(wsId)
        return ProtectedResourceMetadata(
            resource = "$base$cleanSuffix",
            resource_name = "Ricogate MCP â€” $wsName",
            authorization_servers = listOf(authServer),
            bearer_methods_supported = listOf("header"),
            scopes_supported = McpScopes.SUPPORTED_SCOPES
        )
    }

    fun authorizationServerMetadata(
        baseUrl: String,
        workspaceId: String,
        rootScoped: Boolean = false
    ): AuthServerMetadata {
        val base = baseUrl.trimEnd('/')
        val normWs = normalizeWs(workspaceId)
        if (!workspaceExists(normWs)) {
            throw CodedError("NOT_FOUND", "Workspace not found: $workspaceId")
        }
        val issuer = if (rootScoped) {
            base
        } else {
            val seg = routeSegmentFor(normWs)
            "$base/w/$seg"
        }
        return AuthServerMetadata(
            issuer = issuer,
            authorization_endpoint = "$issuer/oauth/authorize",
            token_endpoint = "$issuer/oauth/token",
            registration_endpoint = "$issuer/oauth/register",
            scopes_supported = McpScopes.SUPPORTED_SCOPES,
            response_types_supported = listOf("code"),
            grant_types_supported = listOf("authorization_code", "refresh_token"),
            code_challenge_methods_supported = listOf("S256"),
            token_endpoint_auth_methods_supported = listOf("none"),
            authorization_response_iss_parameter_supported = true
        )
    }

    @Synchronized
    fun registerClient(
        clientName: String,
        redirectUris: List<String>,
        workspaceId: String? = null,
        tokenEndpointAuthMethod: String = "none"
    ): RegisteredClient {
        if (redirectUris.isEmpty()) {
            throw CodedError("INVALID_CLIENT_METADATA", "redirect_uris must contain at least one valid URI")
        }
        for (uri in redirectUris) {
            if (!isValidRedirectUri(uri)) {
                throw CodedError("INVALID_REDIRECT_URI", "Invalid redirect URI: $uri")
            }
        }
        if (tokenEndpointAuthMethod != "none") {
            throw CodedError("INVALID_CLIENT_METADATA", "Only token_endpoint_auth_method=none (public PKCE clients) is supported")
        }
        val normWs = workspaceId?.let { normalizeWs(it) }
        if (normWs != null && !workspaceExists(normWs)) {
            throw CodedError("NOT_FOUND", "Workspace not found: $workspaceId")
        }
        val clientId = "rgc_${randomHex(12)}"
        val client = RegisteredClient(
            clientId = clientId,
            clientName = clientName.trim().ifEmpty { "MCP Client" },
            redirectUris = redirectUris.toList(),
            workspaceId = normWs,
            tokenEndpointAuthMethod = tokenEndpointAuthMethod
        )
        clients[clientId] = client
        onStateChanged?.invoke()
        return client
    }

    @Synchronized
    fun getClient(clientId: String): RegisteredClient? = clients[clientId]

    @Synchronized
    fun listPendingRequests(): List<PendingAuthRequest> {
        val now = nowMs()
        pendingRequests.entries.removeIf { now - it.value.createdAtMs >= PENDING_TTL_MS }
        return pendingRequests.values.filter { it.status == PendingAuthStatus.PENDING }
    }

    @Synchronized
    fun getPendingRequest(reqId: String): PendingAuthRequest? {
        val req = pendingRequests[reqId] ?: return null
        if (nowMs() - req.createdAtMs >= PENDING_TTL_MS) {
            pendingRequests.remove(reqId)
            return null
        }
        return req
    }

    @Synchronized
    fun createPendingAuthorization(
        workspaceId: String,
        clientId: String,
        redirectUri: String,
        scope: String?,
        state: String?,
        codeChallenge: String,
        codeChallengeMethod: String,
        oauthPrefix: String = "",
        originBase: String = ""
    ): PendingAuthRequest {
        val normWs = normalizeWs(workspaceId)
        if (!workspaceExists(normWs)) {
            throw CodedError("NOT_FOUND", "Workspace not found: $workspaceId")
        }
        val client = clients[clientId]
            ?: throw CodedError("INVALID_CLIENT", "Unknown OAuth client: $clientId")
        if (client.workspaceId != null && client.workspaceId != normWs) {
            throw CodedError("INVALID_CLIENT", "Client $clientId is not registered for workspace $normWs")
        }
        if (client.redirectUris.none { redirectUriMatches(it, redirectUri) }) {
            throw CodedError("INVALID_REDIRECT_URI", "redirect_uri does not match registered client")
        }
        if (codeChallengeMethod != "S256" || codeChallenge.isBlank()) {
            throw CodedError("INVALID_REQUEST", "PKCE S256 code_challenge is required")
        }
        val parsedScopes = McpScopes.parseScopes(scope)
        if (!parsedScopes.ok) {
            throw CodedError("INVALID_SCOPE", "Unsupported OAuth scopes: ${parsedScopes.invalid.joinToString(", ")}")
        }

        val req = PendingAuthRequest(
            reqId = "req_${randomHex(12)}",
            workspaceId = normWs,
            clientId = clientId,
            redirectUri = redirectUri,
            scope = parsedScopes.canonicalScope,
            state = state,
            codeChallenge = codeChallenge,
            verifyCode = generateVerifyCode(),
            createdAtMs = nowMs(),
            status = PendingAuthStatus.PENDING,
            authCode = null,
            oauthPrefix = oauthPrefix,
            originBase = originBase
        )
        pendingRequests[req.reqId] = req
        onPendingRequestCreated?.invoke(req)
        return req
    }

    @Synchronized
    fun decidePendingRequest(reqId: String, approve: Boolean): String? {
        val req = pendingRequests[reqId] ?: return null
        val now = nowMs()
        if (now - req.createdAtMs >= PENDING_TTL_MS) {
            pendingRequests.remove(reqId)
            return null
        }
        if (req.status != PendingAuthStatus.PENDING) {
            return if (req.status == PendingAuthStatus.APPROVED) req.authCode else null
        }
        if (!approve) {
            pendingRequests[reqId] = req.copy(
                status = PendingAuthStatus.DENIED,
                authCode = null
            )
            return null
        }

        val code = "rgac_${randomHex(20)}"
        authCodes[code] = AuthCodeRecord(
            code = code,
            workspaceId = req.workspaceId,
            clientId = req.clientId,
            redirectUri = req.redirectUri,
            scope = req.scope,
            codeChallenge = req.codeChallenge,
            expiresAtMs = now + AUTH_CODE_TTL_MS
        )
        pendingRequests[reqId] = req.copy(
            status = PendingAuthStatus.APPROVED,
            authCode = code
        )
        return code
    }

    @Synchronized
    fun getPendingStatus(reqId: String, workspaceId: String): String {
        val normWs = normalizeWs(workspaceId)
        val req = pendingRequests[reqId] ?: return "expired"
        if (req.workspaceId != normWs) return "expired"
        if (nowMs() - req.createdAtMs >= PENDING_TTL_MS) {
            pendingRequests.remove(reqId)
            return "expired"
        }
        return when (req.status) {
            PendingAuthStatus.PENDING -> "pending"
            PendingAuthStatus.APPROVED -> "approved"
            PendingAuthStatus.DENIED -> "denied"
        }
    }

    @Synchronized
    fun completePendingRequest(
        reqId: String,
        workspaceId: String,
        fallbackBaseUrl: String
    ): CompletionRedirect? {
        val normWs = normalizeWs(workspaceId)
        val req = pendingRequests[reqId] ?: return null
        if (req.workspaceId != normWs) return null
        if (nowMs() - req.createdAtMs >= PENDING_TTL_MS) {
            pendingRequests.remove(reqId)
            return null
        }
        if (req.status == PendingAuthStatus.PENDING) return null

        pendingRequests.remove(reqId)

        val base = (req.originBase.ifBlank { fallbackBaseUrl }).trimEnd('/')
        val issuer = "$base${req.oauthPrefix}"
        val params = ArrayList<String>(4)
        if (req.status == PendingAuthStatus.APPROVED && !req.authCode.isNullOrBlank()) {
            params.add("code=${encodeQueryParam(req.authCode)}")
        } else {
            params.add("error=access_denied")
        }
        if (!req.state.isNullOrEmpty()) {
            params.add("state=${encodeQueryParam(req.state)}")
        }
        if (issuer.isNotBlank()) {
            params.add("iss=${encodeQueryParam(issuer)}")
        }
        val sep = if ('?' in req.redirectUri) '&' else '?'
        val redirectUrl = "${req.redirectUri}$sep${params.joinToString("&")}"
        return CompletionRedirect(redirectUrl = redirectUrl, status = req.status)
    }

    @Synchronized
    fun exchangeAuthorizationCode(
        workspaceId: String,
        code: String,
        clientId: String,
        redirectUri: String,
        codeVerifier: String
    ): TokenResponse {
        val normWs = normalizeWs(workspaceId)
        val client = clients[clientId]
        if (client != null && client.workspaceId != null && client.workspaceId != normWs) {
            throw CodedError("INVALID_CLIENT", "Client $clientId is not registered for workspace $normWs")
        }
        val record = authCodes[code]
            ?: throw CodedError("INVALID_GRANT", "Authorization code is invalid or already used")
        val now = nowMs()
        if (now >= record.expiresAtMs) {
            authCodes.remove(code)
            throw CodedError("INVALID_GRANT", "Authorization code has expired")
        }
        if (record.workspaceId != normWs || record.clientId != clientId || record.redirectUri != redirectUri) {
            throw CodedError("INVALID_GRANT", "Authorization code does not match client, workspace, or redirect_uri")
        }
        val computed = computePkceS256(codeVerifier)
        if (!constantTimeEquals(computed, record.codeChallenge)) {
            throw CodedError("INVALID_GRANT", "PKCE S256 code_verifier mismatch")
        }
        // Single-use: consume code on successful verification
        authCodes.remove(code)
        val resp = issueTokenPair(normWs, clientId, record.scope, now)
        onStateChanged?.invoke()
        return resp
    }

    @Synchronized
    fun refreshAccessToken(
        workspaceId: String,
        refreshToken: String,
        clientId: String
    ): TokenResponse {
        val normWs = normalizeWs(workspaceId)
        val client = clients[clientId]
        if (client != null && client.workspaceId != null && client.workspaceId != normWs) {
            throw CodedError("INVALID_CLIENT", "Client $clientId is not registered for workspace $normWs")
        }
        val hash = sha256Hex(refreshToken)
        val rec = tokens[hash]
            ?: throw CodedError("INVALID_GRANT", "Invalid refresh token")
        val now = nowMs()
        if (rec.type != "refresh" || now >= rec.expiresAtMs) {
            tokens.remove(hash)
            throw CodedError("INVALID_GRANT", "Expired or invalid refresh token")
        }
        if (rec.workspaceId != normWs || rec.clientId != clientId) {
            throw CodedError("INVALID_GRANT", "Refresh token does not match workspace or client")
        }
        // Rotate refresh token (and revoke previously linked access token)
        tokens.remove(hash)
        rec.linkedAccessHash?.let { tokens.remove(it) }
        val resp = issueTokenPair(normWs, clientId, rec.scope, now)
        onStateChanged?.invoke()
        return resp
    }

    private fun issueTokenPair(workspaceId: String, clientId: String, scope: String, now: Long): TokenResponse {
        val accessToken = "rgat_${randomHex(24)}"
        val refreshToken = "rgrt_${randomHex(24)}"
        val accessHash = sha256Hex(accessToken)
        val refreshHash = sha256Hex(refreshToken)

        tokens[accessHash] = TokenRecord(
            hash = accessHash,
            type = "access",
            workspaceId = workspaceId,
            clientId = clientId,
            scope = scope,
            expiresAtMs = now + ACCESS_TOKEN_TTL_MS
        )
        tokens[refreshHash] = TokenRecord(
            hash = refreshHash,
            type = "refresh",
            workspaceId = workspaceId,
            clientId = clientId,
            scope = scope,
            expiresAtMs = now + REFRESH_TOKEN_TTL_MS,
            linkedAccessHash = accessHash
        )
        return TokenResponse(
            accessToken = accessToken,
            tokenType = "Bearer",
            expiresIn = ACCESS_TOKEN_TTL_MS / 1000L,
            refreshToken = refreshToken,
            scope = scope
        )
    }

    @Synchronized
    fun verifyBearer(token: String, expectedWorkspaceId: String): VerifiedAuthContext? {
        if (token.isBlank()) return null
        val hash = sha256Hex(token)
        val rec = tokens[hash] ?: return null
        if (rec.type != "access") return null
        if (nowMs() >= rec.expiresAtMs) return null
        val expectedWs = normalizeWs(expectedWorkspaceId)
        if (rec.workspaceId != expectedWs) return null
        val parsed = McpScopes.parseScopes(rec.scope)
        if (!parsed.ok) return null
        return VerifiedAuthContext(
            workspaceId = rec.workspaceId,
            scopes = parsed.scopes,
            clientId = rec.clientId,
            isWorkspaceBearer = false
        )
    }

    @Synchronized
    fun revokeWorkspace(workspaceId: String): Int {
        val normWs = normalizeWs(workspaceId)
        var removed = 0
        val tokIt = tokens.entries.iterator()
        while (tokIt.hasNext()) {
            if (tokIt.next().value.workspaceId == normWs) {
                tokIt.remove()
                removed++
            }
        }
        val codeIt = authCodes.entries.iterator()
        while (codeIt.hasNext()) {
            if (codeIt.next().value.workspaceId == normWs) {
                codeIt.remove()
                removed++
            }
        }
        val pendIt = pendingRequests.entries.iterator()
        while (pendIt.hasNext()) {
            if (pendIt.next().value.workspaceId == normWs) {
                pendIt.remove()
                removed++
            }
        }
        if (removed > 0) onStateChanged?.invoke()
        return removed
    }

    @Synchronized
    fun revokeClient(clientId: String, workspaceId: String? = null): Int {
        val normWs = workspaceId?.let { normalizeWs(it) }
        var removed = 0
        if (normWs == null) {
            if (clients.remove(clientId) != null) removed++
        }
        val tokIt = tokens.entries.iterator()
        while (tokIt.hasNext()) {
            val v = tokIt.next().value
            if (v.clientId == clientId && (normWs == null || v.workspaceId == normWs)) {
                tokIt.remove()
                removed++
            }
        }
        val codeIt = authCodes.entries.iterator()
        while (codeIt.hasNext()) {
            val v = codeIt.next().value
            if (v.clientId == clientId && (normWs == null || v.workspaceId == normWs)) {
                codeIt.remove()
                removed++
            }
        }
        val pendIt = pendingRequests.entries.iterator()
        while (pendIt.hasNext()) {
            val v = pendIt.next().value
            if (v.clientId == clientId && (normWs == null || v.workspaceId == normWs)) {
                pendIt.remove()
                removed++
            }
        }
        if (removed > 0) onStateChanged?.invoke()
        return removed
    }

    @Synchronized
    fun serializeState(): String {
        val now = nowMs()
        val activeTokens = tokens.values
            .filter { it.expiresAtMs > now }
            .map {
                PersistedTokenRecord(
                    hash = it.hash,
                    type = it.type,
                    workspaceId = it.workspaceId,
                    clientId = it.clientId,
                    scope = it.scope,
                    expiresAtMs = it.expiresAtMs,
                    linkedAccessHash = it.linkedAccessHash
                )
            }
        val payload = PersistedOAuthState(
            version = 1,
            clients = clients.values.toList(),
            tokens = activeTokens
        )
        return stateJson.encodeToString(payload)
    }

    @Synchronized
    fun restoreState(serialized: String) {
        if (serialized.isBlank()) return
        val parsed = stateJson.decodeFromString<PersistedOAuthState>(serialized)
        val now = nowMs()
        clients.clear()
        for (c in parsed.clients) {
            clients[c.clientId] = c
        }
        tokens.clear()
        for (t in parsed.tokens) {
            if (t.expiresAtMs > now) {
                tokens[t.hash] = TokenRecord(
                    hash = t.hash,
                    type = t.type,
                    workspaceId = t.workspaceId,
                    clientId = t.clientId,
                    scope = t.scope,
                    expiresAtMs = t.expiresAtMs,
                    linkedAccessHash = t.linkedAccessHash
                )
            }
        }
    }

    companion object {
        private const val PENDING_TTL_MS = 5L * 60L * 1000L
        private const val AUTH_CODE_TTL_MS = 60_000L
        private const val ACCESS_TOKEN_TTL_MS = 86_400_000L
        private const val REFRESH_TOKEN_TTL_MS = 30L * 86_400_000L
        private val WS_SUFFIX_REGEX = Regex("^/w/(ws_default|ws_[a-zA-Z0-9_-]+)(?:/.*)?$")

        fun computePkceS256(codeVerifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        internal fun sha256Hex(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format("%02x", b))
            return sb.toString()
        }

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8)
            )
    }
}
