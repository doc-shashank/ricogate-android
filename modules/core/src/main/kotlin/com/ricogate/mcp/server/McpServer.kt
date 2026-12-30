package com.ricogate.mcp.server

import com.ricogate.mcp.auth.McpScopes
import com.ricogate.mcp.auth.OAuthManager
import com.ricogate.mcp.auth.VerifiedAuthContext
import com.ricogate.mcp.security.CodedError
import com.ricogate.mcp.security.SlidingWindowRateLimiter
import com.ricogate.mcp.theme.OAuthConsentHtml
import com.ricogate.mcp.theme.RicogateThemeId
import com.ricogate.mcp.tools.AndroidToolRegistry
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ParsedTransportRoute(
    val workspaceId: String,
    val canonicalPath: String,
    val pathToken: String = "",
    val isLegacyRootRoute: Boolean = false
)

data class WorkspaceRuntime(
    val id: String,
    val name: String,
    val bearerToken: String,
    val readOnly: Boolean = false,
    val toolRegistry: AndroidToolRegistry,
    val readOnlyProvider: () -> Boolean = { readOnly }
)

private data class McpSession(
    val sessionId: String,
    val workspaceId: String,
    val protocolVersion: String,
    val createdAtMs: Long
)

object McpProtocol {
    const val LATEST_PROTOCOL_VERSION = "2025-11-25"
    val SUPPORTED_PROTOCOL_VERSIONS = setOf("2024-11-05", "2025-03-26", "2025-06-18", LATEST_PROTOCOL_VERSION)

    private val ISO_DATE_RE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val WS_TRANSPORT_RE = Regex("^/w/(ws_default|ws_[a-zA-Z0-9_-]+)(/(mcp|sse|messages|call)(?:/([^/]+))?)$")
    private val ROOT_MCP_TOKEN_RE = Regex("^/mcp/([^/]+)$")

    fun parseTransportRoute(pathname: String): ParsedTransportRoute? {
        val wsMatch = WS_TRANSPORT_RE.matchEntire(pathname)
        if (wsMatch != null) {
            val seg = wsMatch.groupValues[1]
            val wsId = if (seg == "ws_default") "default" else seg
            val endpoint = wsMatch.groupValues[3]
            val canonicalPath = "/$endpoint"
            val rawTok = wsMatch.groupValues[4]
            if (rawTok.isNotEmpty() && canonicalPath != "/mcp") return null
            val decoded = if (rawTok.isNotEmpty()) {
                URLDecoder.decode(rawTok, StandardCharsets.UTF_8.name())
            } else {
                ""
            }
            return ParsedTransportRoute(
                workspaceId = wsId,
                canonicalPath = canonicalPath,
                pathToken = decoded,
                isLegacyRootRoute = false
            )
        }
        val rootTok = ROOT_MCP_TOKEN_RE.matchEntire(pathname)
        if (rootTok != null) {
            return ParsedTransportRoute(
                workspaceId = "default",
                canonicalPath = "/mcp",
                pathToken = URLDecoder.decode(rootTok.groupValues[1], StandardCharsets.UTF_8.name()),
                isLegacyRootRoute = true
            )
        }
        if (pathname == "/mcp" || pathname == "/sse" || pathname == "/messages" || pathname == "/call") {
            return ParsedTransportRoute(
                workspaceId = "default",
                canonicalPath = pathname,
                pathToken = "",
                isLegacyRootRoute = true
            )
        }
        return null
    }

    fun negotiateProtocolVersion(requested: String): String {
        if (requested in SUPPORTED_PROTOCOL_VERSIONS) return requested
        if (ISO_DATE_RE.matches(requested) && requested > LATEST_PROTOCOL_VERSION) {
            return LATEST_PROTOCOL_VERSION
        }
        throw CodedError(
            "UNSUPPORTED_PROTOCOL_VERSION",
            "Unsupported protocolVersion \"$requested\". Supported: ${SUPPORTED_PROTOCOL_VERSIONS.joinToString(", ")}"
        )
    }
}

private val mcpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private const val MAX_OAUTH_BODY_BYTES = 64 * 1024
private const val MAX_MCP_BODY_BYTES = 2 * 1024 * 1024

fun Application.ricogateMcpModule(
    workspaces: Map<String, WorkspaceRuntime>,
    oauthManager: OAuthManager,
    publicBaseUrlProvider: () -> String = { "https://phone.tailnet.ts.net" },
    themeProvider: () -> RicogateThemeId = { RicogateThemeId.ORIGINAL_DARK },
    onToolCallCompleted: ((workspaceId: String, toolName: String, summary: String, isError: Boolean, snapshotId: String?) -> Unit)? = null,
    onToolCallDetailed: ((workspaceId: String, toolName: String, summary: String, isError: Boolean, snapshotId: String?, oldSnippet: String?, newSnippet: String?) -> Unit)? = null
) {
    val sessions = ConcurrentHashMap<String, McpSession>()
    val nonceRng = SecureRandom()
    val registerLimiter = SlidingWindowRateLimiter(windowMs = 60_000L, maxPerKey = 10, maxGlobal = 30)
    val authorizeLimiter = SlidingWindowRateLimiter(windowMs = 60_000L, maxPerKey = 30, maxGlobal = 90)
    val tokenLimiter = SlidingWindowRateLimiter(windowMs = 60_000L, maxPerKey = 30, maxGlobal = 90)

    fun randomNonce(): String {
        val bytes = ByteArray(16)
        nonceRng.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    fun applyCorsHeaders(call: ApplicationCall) {
        val origin = call.request.headers[HttpHeaders.Origin]?.trim()
        if (!origin.isNullOrEmpty() &&
            '\r' !in origin && '\n' !in origin &&
            (origin.startsWith("https://", ignoreCase = true) || origin.startsWith("http://", ignoreCase = true))
        ) {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, origin)
            call.response.header(HttpHeaders.Vary, "Origin")
        }
        call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, DELETE, OPTIONS")
        call.response.header(
            HttpHeaders.AccessControlAllowHeaders,
            "Authorization, Content-Type, Accept, Mcp-Session-Id, Mcp-Protocol-Version, X-Ricogate-Mcp-Token"
        )
        call.response.header(HttpHeaders.AccessControlExposeHeaders, "Mcp-Session-Id, WWW-Authenticate")
        call.response.header(HttpHeaders.AccessControlMaxAge, "600")
    }

    intercept(ApplicationCallPipeline.Plugins) {
        applyCorsHeaders(call)
        if (call.request.httpMethod == HttpMethod.Options) {
            call.respondText("", status = HttpStatusCode.NoContent)
            finish()
        }
    }

    fun normalizeWsId(seg: String?): String {
        val clean = seg?.trim().orEmpty()
        return if (clean.isEmpty() || clean == "ws_default") "default" else clean
    }

    fun clientRateKey(call: ApplicationCall): String {
        val fwd = call.request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim()
        if (!fwd.isNullOrEmpty()) return fwd
        return call.request.local.remoteHost.ifBlank { "local" }
    }

    suspend fun respondJson(call: ApplicationCall, status: HttpStatusCode, body: String) {
        call.respondText(body, ContentType.Application.Json, status)
    }

    suspend fun checkRateLimit(call: ApplicationCall, limiter: SlidingWindowRateLimiter): Boolean {
        val decision = limiter.checkAndRecord(clientRateKey(call))
        if (!decision.allowed) {
            call.response.header(HttpHeaders.RetryAfter, decision.retryAfterSeconds.toString())
            respondJson(
                call,
                HttpStatusCode.TooManyRequests,
                """{"error":"rate_limited","error_description":"Too many requests; retry later"}"""
            )
            return false
        }
        return true
    }

    suspend fun readTextCapped(call: ApplicationCall, maxBytes: Int): String? {
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > maxBytes) {
            respondJson(
                call,
                HttpStatusCode.PayloadTooLarge,
                """{"error":"payload_too_large","error_description":"Request body exceeds limit of $maxBytes bytes"}"""
            )
            return null
        }
        val channel = call.receiveChannel()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = channel.readAvailable(buf, 0, buf.size)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                respondJson(
                    call,
                    HttpStatusCode.PayloadTooLarge,
                    """{"error":"payload_too_large","error_description":"Request body exceeds limit of $maxBytes bytes"}"""
                )
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    fun extractBearer(call: ApplicationCall, pathToken: String = ""): String {
        val auth = call.request.headers[HttpHeaders.Authorization].orEmpty()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        val alt = call.request.headers["X-Ricogate-Mcp-Token"]?.trim().orEmpty()
        if (alt.isNotEmpty()) return alt
        return pathToken
    }

    fun authenticate(call: ApplicationCall, ws: WorkspaceRuntime, pathToken: String = ""): VerifiedAuthContext? {
        val token = extractBearer(call, pathToken)
        if (token.isEmpty()) return null
        if (ws.bearerToken.isNotEmpty() && OAuthManager.constantTimeEquals(token, ws.bearerToken)) {
            return VerifiedAuthContext(
                workspaceId = ws.id,
                scopes = setOf("mcp"),
                clientId = null,
                isWorkspaceBearer = true
            )
        }
        return oauthManager.verifyBearer(token, ws.id)
    }

    suspend fun respondUnauthorized(call: ApplicationCall, ws: WorkspaceRuntime, isLegacyRoot: Boolean) {
        val base = publicBaseUrlProvider().trimEnd('/')
        val seg = if (ws.id == "default") "ws_default" else ws.id
        val prSuffix = if (isLegacyRoot) "" else "/w/$seg/mcp"
        call.response.header(
            HttpHeaders.WWWAuthenticate,
            """Bearer resource_metadata="$base/.well-known/oauth-protected-resource$prSuffix", scope="mcp""""
        )
        respondJson(call, HttpStatusCode.Unauthorized, """{"error":"Unauthorized"}""")
    }

    suspend fun handleProtectedResource(call: ApplicationCall, suffix: String) {
        try {
            val meta = oauthManager.protectedResourceMetadata(publicBaseUrlProvider(), suffix)
            respondJson(call, HttpStatusCode.OK, mcpJson.encodeToString(meta))
        } catch (e: CodedError) {
            respondJson(
                call,
                HttpStatusCode.NotFound,
                buildJsonObject { put("error", e.code); put("error_description", e.message) }.toString()
            )
        }
    }

    suspend fun handleAuthServerMetadata(call: ApplicationCall, wsSeg: String?, rootScoped: Boolean) {
        try {
            val meta = oauthManager.authorizationServerMetadata(
                baseUrl = publicBaseUrlProvider(),
                workspaceId = normalizeWsId(wsSeg),
                rootScoped = rootScoped
            )
            respondJson(call, HttpStatusCode.OK, mcpJson.encodeToString(meta))
        } catch (e: CodedError) {
            respondJson(
                call,
                HttpStatusCode.NotFound,
                buildJsonObject { put("error", e.code); put("error_description", e.message) }.toString()
            )
        }
    }

    suspend fun handleOAuthRegister(call: ApplicationCall, wsSeg: String?) {
        if (!checkRateLimit(call, registerLimiter)) return
        val rawBody = readTextCapped(call, MAX_OAUTH_BODY_BYTES) ?: return
        try {
            val body = Json.parseToJsonElement(rawBody).jsonObject
            val clientName = body["client_name"]?.jsonPrimitive?.content ?: "MCP Client"
            val redirectUris = body["redirect_uris"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            val authMethod = body["token_endpoint_auth_method"]?.jsonPrimitive?.content ?: "none"
            val boundWs = wsSeg?.let { normalizeWsId(it) }
            val reg = oauthManager.registerClient(
                clientName = clientName,
                redirectUris = redirectUris,
                workspaceId = boundWs,
                tokenEndpointAuthMethod = authMethod
            )
            val resp = buildJsonObject {
                put("client_id", reg.clientId)
                put("client_name", reg.clientName)
                put("redirect_uris", buildJsonArray { reg.redirectUris.forEach { add(JsonPrimitive(it)) } })
                put("token_endpoint_auth_method", reg.tokenEndpointAuthMethod)
            }
            respondJson(call, HttpStatusCode.Created, resp.toString())
        } catch (e: CodedError) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject { put("error", e.code.lowercase()); put("error_description", e.message) }.toString()
            )
        } catch (e: Exception) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject { put("error", "invalid_client_metadata"); put("error_description", e.message ?: "Bad request") }.toString()
            )
        }
    }

    suspend fun respondConsentHtml(
        call: ApplicationCall,
        status: HttpStatusCode,
        wsName: String,
        clientName: String,
        verifyCode: String,
        scopes: List<String>,
        reqId: String,
        oauthPrefix: String,
        error: String = "",
        showFallbackOpen: Boolean = false
    ) {
        val nonce = randomNonce()
        val html = OAuthConsentHtml.render(
            theme = themeProvider(),
            workspaceName = wsName,
            clientName = clientName,
            verifyCode = verifyCode,
            scopeList = scopes,
            reqId = reqId,
            oauthPrefix = oauthPrefix,
            nonce = nonce,
            error = error,
            showFallbackOpen = showFallbackOpen
        )
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.Pragma, "no-cache")
        call.response.header("X-Frame-Options", "DENY")
        call.response.header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; img-src data:; script-src 'nonce-$nonce'; connect-src 'self'; frame-ancestors 'none'"
        )
        call.respondText(html, ContentType.Text.Html, status)
    }

    suspend fun handleOAuthAuthorizeGet(call: ApplicationCall, wsSeg: String?) {
        if (!checkRateLimit(call, authorizeLimiter)) return
        val wsId = normalizeWsId(wsSeg)
        val ws = workspaces[wsId]
        if (ws == null) {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        val params = call.request.queryParameters
        val responseType = params["response_type"].orEmpty()
        if (responseType != "code") {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                """{"error":"unsupported_response_type","error_description":"response_type must be code"}"""
            )
            return
        }
        val clientId = params["client_id"].orEmpty()
        val redirectUri = params["redirect_uri"].orEmpty()
        val scope = params["scope"]
        val state = params["state"]
        val codeChallenge = params["code_challenge"].orEmpty()
        val codeChallengeMethod = params["code_challenge_method"].orEmpty()
        val oauthPrefix = if (wsSeg != null) "/w/$wsSeg" else ""
        try {
            val pending = oauthManager.createPendingAuthorization(
                workspaceId = wsId,
                clientId = clientId,
                redirectUri = redirectUri,
                scope = scope,
                state = state,
                codeChallenge = codeChallenge,
                codeChallengeMethod = codeChallengeMethod,
                oauthPrefix = oauthPrefix,
                originBase = publicBaseUrlProvider()
            )
            val clientName = oauthManager.getClient(clientId)?.clientName ?: clientId
            val scopes = McpScopes.parseScopes(pending.scope).scopes.toList()
            respondConsentHtml(
                call = call,
                status = HttpStatusCode.OK,
                wsName = ws.name,
                clientName = clientName,
                verifyCode = pending.verifyCode,
                scopes = scopes,
                reqId = pending.reqId,
                oauthPrefix = oauthPrefix
            )
        } catch (e: CodedError) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject { put("error", e.code.lowercase()); put("error_description", e.message) }.toString()
            )
        }
    }

    suspend fun handleOAuthAuthorizePost(call: ApplicationCall, wsSeg: String?) {
        if (!checkRateLimit(call, authorizeLimiter)) return
        val wsId = normalizeWsId(wsSeg)
        val ws = workspaces[wsId]
        if (ws == null) {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        val rawBody = readTextCapped(call, MAX_OAUTH_BODY_BYTES) ?: return
        val params = rawBody.parseUrlEncodedParameters()
        val reqId = params["req_id"].orEmpty()
        val decision = params["decision"].orEmpty().lowercase()
        val token = params["token"].orEmpty().trim()
        val oauthPrefix = if (wsSeg != null) "/w/$wsSeg" else ""

        val pending = oauthManager.getPendingRequest(reqId)
        if (pending == null || pending.workspaceId != wsId) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                """{"error":"invalid_request","error_description":"Authorization request expired or not found"}"""
            )
            return
        }

        if (decision == "deny") {
            oauthManager.decidePendingRequest(reqId, approve = false)
            val completion = oauthManager.completePendingRequest(reqId, wsId, publicBaseUrlProvider())
            if (completion != null) {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header(HttpHeaders.Location, completion.redirectUrl)
                call.respondText("", status = HttpStatusCode.Found)
            } else {
                respondJson(call, HttpStatusCode.BadRequest, """{"error":"invalid_request"}""")
            }
            return
        }

        val tokenOk = ws.bearerToken.isNotEmpty() && token.isNotEmpty() && OAuthManager.constantTimeEquals(token, ws.bearerToken)
        if (!tokenOk) {
            val clientName = oauthManager.getClient(pending.clientId)?.clientName ?: pending.clientId
            val scopes = McpScopes.parseScopes(pending.scope).scopes.toList()
            respondConsentHtml(
                call = call,
                status = HttpStatusCode.Forbidden,
                wsName = ws.name,
                clientName = clientName,
                verifyCode = pending.verifyCode,
                scopes = scopes,
                reqId = pending.reqId,
                oauthPrefix = oauthPrefix,
                error = "Invalid workspace bearer token.",
                showFallbackOpen = true
            )
            return
        }

        oauthManager.decidePendingRequest(reqId, approve = true)
        val completion = oauthManager.completePendingRequest(reqId, wsId, publicBaseUrlProvider())
        if (completion != null) {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header(HttpHeaders.Location, completion.redirectUrl)
            call.respondText("", status = HttpStatusCode.Found)
        } else {
            respondJson(call, HttpStatusCode.BadRequest, """{"error":"invalid_request"}""")
        }
    }

    suspend fun handleOAuthAuthorizeStatus(call: ApplicationCall, wsSeg: String?) {
        val wsId = normalizeWsId(wsSeg)
        val reqId = call.request.queryParameters["req_id"].orEmpty()
        val status = oauthManager.getPendingStatus(reqId, wsId)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        respondJson(call, HttpStatusCode.OK, buildJsonObject { put("status", status) }.toString())
    }

    suspend fun handleOAuthAuthorizeComplete(call: ApplicationCall, wsSeg: String?) {
        val wsId = normalizeWsId(wsSeg)
        val reqId = call.request.queryParameters["req_id"].orEmpty()
        val completion = oauthManager.completePendingRequest(reqId, wsId, publicBaseUrlProvider())
        if (completion == null) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                """{"error":"invalid_request","error_description":"Authorization request is pending, unknown, or expired"}"""
            )
            return
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.Location, completion.redirectUrl)
        call.respondText("", status = HttpStatusCode.Found)
    }

    suspend fun handleOAuthToken(call: ApplicationCall, wsSeg: String?) {
        if (!checkRateLimit(call, tokenLimiter)) return
        val wsId = normalizeWsId(wsSeg)
        val rawBody = readTextCapped(call, MAX_OAUTH_BODY_BYTES) ?: return
        try {
            val params = rawBody.parseUrlEncodedParameters()
            val grantType = params["grant_type"].orEmpty()
            val clientId = params["client_id"].orEmpty()
            val tokenResp = when (grantType) {
                "authorization_code" -> oauthManager.exchangeAuthorizationCode(
                    workspaceId = wsId,
                    code = params["code"].orEmpty(),
                    clientId = clientId,
                    redirectUri = params["redirect_uri"].orEmpty(),
                    codeVerifier = params["code_verifier"].orEmpty()
                )
                "refresh_token" -> oauthManager.refreshAccessToken(
                    workspaceId = wsId,
                    refreshToken = params["refresh_token"].orEmpty(),
                    clientId = clientId
                )
                else -> throw CodedError("UNSUPPORTED_GRANT_TYPE", "Unsupported grant_type: $grantType")
            }
            val json = buildJsonObject {
                put("access_token", tokenResp.accessToken)
                put("token_type", tokenResp.tokenType)
                put("expires_in", tokenResp.expiresIn)
                put("refresh_token", tokenResp.refreshToken)
                put("scope", tokenResp.scope)
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            respondJson(call, HttpStatusCode.OK, json.toString())
        } catch (e: CodedError) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject { put("error", e.code.lowercase()); put("error_description", e.message) }.toString()
            )
        }
    }

    suspend fun handleMcpPost(call: ApplicationCall) {
        val route = McpProtocol.parseTransportRoute(call.request.path())
        if (route == null || route.canonicalPath != "/mcp") {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"Not found"}""")
            return
        }
        val ws = workspaces[route.workspaceId]
        if (ws == null) {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"Workspace not found"}""")
            return
        }
        val authCtx = authenticate(call, ws, route.pathToken)
        if (authCtx == null) {
            respondUnauthorized(call, ws, route.isLegacyRootRoute)
            return
        }

        val rawBody = readTextCapped(call, MAX_MCP_BODY_BYTES) ?: return
        val msg = try {
            Json.parseToJsonElement(rawBody).jsonObject
        } catch (_: Exception) {
            respondJson(
                call,
                HttpStatusCode.BadRequest,
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", JsonNull)
                    put("error", buildJsonObject { put("code", -32700); put("message", "Parse error") })
                }.toString()
            )
            return
        }

        // JSON-RPC 2.0 notifications omit "id" and must receive 202 Accepted with no body
        if ("id" !in msg) {
            call.respondText("", ContentType.Application.Json, HttpStatusCode.Accepted)
            return
        }

        val id: JsonElement = msg["id"] ?: JsonNull
        val method = msg["method"]?.jsonPrimitive?.content.orEmpty()
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())

        fun okJson(result: JsonElement): String = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString()

        fun errJson(code: Int, message: String): String = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject { put("code", code); put("message", message) })
        }.toString()

        when (method) {
            "initialize" -> {
                val requested = params["protocolVersion"]?.jsonPrimitive?.content
                if (requested == null) {
                    respondJson(call, HttpStatusCode.OK, errJson(-32602, "Invalid params: protocolVersion required"))
                    return
                }
                val negotiated = try {
                    McpProtocol.negotiateProtocolVersion(requested)
                } catch (e: CodedError) {
                    respondJson(call, HttpStatusCode.OK, errJson(-32602, e.message))
                    return
                }
                val sessionId = call.request.headers["Mcp-Session-Id"]?.takeIf { it.isNotBlank() }
                    ?: UUID.randomUUID().toString()
                sessions[sessionId] = McpSession(
                    sessionId = sessionId,
                    workspaceId = ws.id,
                    protocolVersion = negotiated,
                    createdAtMs = System.currentTimeMillis()
                )
                call.response.header("Mcp-Session-Id", sessionId)
                val result = buildJsonObject {
                    put("protocolVersion", negotiated)
                    put("capabilities", buildJsonObject {
                        put("tools", buildJsonObject { put("listChanged", true) })
                    })
                    put("serverInfo", buildJsonObject {
                        put("name", "Ricogate MCP Android")
                        put("version", "0.0.33")
                    })
                }
                respondJson(call, HttpStatusCode.OK, okJson(result))
            }

            "ping" -> {
                respondJson(call, HttpStatusCode.OK, okJson(JsonObject(emptyMap())))
            }

            "tools/list" -> {
                val effectiveAuth = if (ws.readOnlyProvider()) {
                    authCtx.copy(scopes = setOf("mcp:read"))
                } else {
                    authCtx
                }
                val tools = ws.toolRegistry.toolList(effectiveAuth)
                val result = buildJsonObject {
                    put("tools", buildJsonArray {
                        for (t in tools) {
                            add(buildJsonObject {
                                put("name", t.name)
                                put("description", t.description)
                                put("inputSchema", t.inputSchema)
                                put("annotations", buildJsonObject {
                                    put("readOnlyHint", t.annotations.readOnlyHint)
                                    put("destructiveHint", t.annotations.destructiveHint)
                                    put("idempotentHint", t.annotations.idempotentHint)
                                })
                            })
                        }
                    })
                }
                respondJson(call, HttpStatusCode.OK, okJson(result))
            }

            "tools/call" -> {
                val name = params["name"]?.jsonPrimitive?.content.orEmpty()
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                if (name.isEmpty()) {
                    respondJson(call, HttpStatusCode.OK, errJson(-32602, "Invalid params: tool name required"))
                    return
                }
                val effectiveAuth = if (ws.readOnlyProvider()) {
                    authCtx.copy(scopes = setOf("mcp:read"))
                } else {
                    authCtx
                }
                val res = ws.toolRegistry.callTool(name, args, effectiveAuth)
                val firstLine = res.text.lineSequence().firstOrNull().orEmpty()
                onToolCallCompleted?.invoke(ws.id, name, firstLine, res.isError, res.snapshotId)
                onToolCallDetailed?.invoke(
                    ws.id,
                    name,
                    firstLine,
                    res.isError,
                    res.snapshotId,
                    res.oldSnippet,
                    res.newSnippet
                )
                val result = buildJsonObject {
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", res.text)
                        })
                    })
                    put("isError", res.isError)
                }
                respondJson(call, HttpStatusCode.OK, okJson(result))
            }

            else -> {
                respondJson(call, HttpStatusCode.OK, errJson(-32601, "Method not found: $method"))
            }
        }
    }

    suspend fun handleMcpGetSse(call: ApplicationCall) {
        val route = McpProtocol.parseTransportRoute(call.request.path())
        if (route == null || route.canonicalPath != "/mcp") {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"Not found"}""")
            return
        }
        val ws = workspaces[route.workspaceId]
        if (ws == null) {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"Workspace not found"}""")
            return
        }
        val authCtx = authenticate(call, ws, route.pathToken)
        if (authCtx == null) {
            respondUnauthorized(call, ws, route.isLegacyRootRoute)
            return
        }
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Accel-Buffering", "no")
        call.respondTextWriter(contentType = ContentType.Text.EventStream, status = HttpStatusCode.OK) {
            write(": connected\n\n")
            flush()
            try {
                while (true) {
                    delay(25_000L)
                    write(": ping\n\n")
                    flush()
                }
            } catch (_: Exception) {
                // Client disconnected
            }
        }
    }

    suspend fun handleMcpDelete(call: ApplicationCall) {
        val route = McpProtocol.parseTransportRoute(call.request.path())
        if (route == null || route.canonicalPath != "/mcp") {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"Not found"}""")
            return
        }
        val ws = workspaces[route.workspaceId]
        if (ws == null) {
            respondJson(call, HttpStatusCode.NotFound, """{"error":"Workspace not found"}""")
            return
        }
        val authCtx = authenticate(call, ws, route.pathToken)
        if (authCtx == null) {
            respondUnauthorized(call, ws, route.isLegacyRootRoute)
            return
        }
        call.request.headers["Mcp-Session-Id"]?.let { sessions.remove(it) }
        call.respondText("", ContentType.Application.Json, HttpStatusCode.NoContent)
    }

    routing {
        // RFC 9728 Protected Resource Metadata
        get("/.well-known/oauth-protected-resource") {
            handleProtectedResource(call, "")
        }
        get("/.well-known/oauth-protected-resource/{suffix...}") {
            val parts = call.parameters.getAll("suffix").orEmpty()
            val suffix = if (parts.isEmpty()) "" else "/" + parts.joinToString("/")
            handleProtectedResource(call, suffix)
        }

        // RFC 8414 Authorization Server Metadata (root + workspace-scoped + insertion paths)
        get("/.well-known/oauth-authorization-server") { handleAuthServerMetadata(call, "default", rootScoped = true) }
        get("/.well-known/openid-configuration") { handleAuthServerMetadata(call, "default", rootScoped = true) }
        get("/.well-known/oauth-authorization-server/w/{wsSeg}") { handleAuthServerMetadata(call, call.parameters["wsSeg"], rootScoped = false) }
        get("/.well-known/oauth-authorization-server/w/{wsSeg}/mcp") { handleAuthServerMetadata(call, call.parameters["wsSeg"], rootScoped = false) }
        get("/.well-known/openid-configuration/w/{wsSeg}") { handleAuthServerMetadata(call, call.parameters["wsSeg"], rootScoped = false) }
        get("/w/{wsSeg}/.well-known/oauth-authorization-server") { handleAuthServerMetadata(call, call.parameters["wsSeg"], rootScoped = false) }
        get("/w/{wsSeg}/.well-known/openid-configuration") { handleAuthServerMetadata(call, call.parameters["wsSeg"], rootScoped = false) }

        // OAuth 2.1 Registration, Authorization, Polling, Completion & Token endpoints
        post("/oauth/register") { handleOAuthRegister(call, null) }
        post("/w/{wsSeg}/oauth/register") { handleOAuthRegister(call, call.parameters["wsSeg"]) }
        get("/oauth/authorize") { handleOAuthAuthorizeGet(call, null) }
        get("/w/{wsSeg}/oauth/authorize") { handleOAuthAuthorizeGet(call, call.parameters["wsSeg"]) }
        post("/oauth/authorize") { handleOAuthAuthorizePost(call, null) }
        post("/w/{wsSeg}/oauth/authorize") { handleOAuthAuthorizePost(call, call.parameters["wsSeg"]) }
        get("/oauth/authorize/status") { handleOAuthAuthorizeStatus(call, null) }
        get("/w/{wsSeg}/oauth/authorize/status") { handleOAuthAuthorizeStatus(call, call.parameters["wsSeg"]) }
        get("/oauth/authorize/complete") { handleOAuthAuthorizeComplete(call, null) }
        get("/w/{wsSeg}/oauth/authorize/complete") { handleOAuthAuthorizeComplete(call, call.parameters["wsSeg"]) }
        post("/oauth/token") { handleOAuthToken(call, null) }
        post("/w/{wsSeg}/oauth/token") { handleOAuthToken(call, call.parameters["wsSeg"]) }

        // Streamable HTTP MCP endpoints (workspace-scoped + legacy /mcp)
        post("/mcp") { handleMcpPost(call) }
        post("/mcp/{token}") { handleMcpPost(call) }
        post("/w/{wsSeg}/mcp") { handleMcpPost(call) }
        post("/w/{wsSeg}/mcp/{token}") { handleMcpPost(call) }

        get("/mcp") { handleMcpGetSse(call) }
        get("/mcp/{token}") { handleMcpGetSse(call) }
        get("/w/{wsSeg}/mcp") { handleMcpGetSse(call) }
        get("/w/{wsSeg}/mcp/{token}") { handleMcpGetSse(call) }

        delete("/mcp") { handleMcpDelete(call) }
        delete("/mcp/{token}") { handleMcpDelete(call) }
        delete("/w/{wsSeg}/mcp") { handleMcpDelete(call) }
        delete("/w/{wsSeg}/mcp/{token}") { handleMcpDelete(call) }
    }
}
