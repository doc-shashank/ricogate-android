package com.ricogate.mcp.server

import com.ricogate.mcp.auth.OAuthManager
import com.ricogate.mcp.security.PathGuard
import com.ricogate.mcp.tools.AndroidToolRegistry
import com.ricogate.mcp.tools.DirectWorkspaceFs
import io.ktor.client.request.delete
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class OAuthAndMcpBugfixRegressionTest {

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        return rawQuery.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name()) to
                URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
        }.toMap()
    }

    @Test
    fun `bug1 oauth authorize consent HTML polls status endpoint and completes 302 redirect with code state and iss`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val wsDefault = WorkspaceRuntime(
                id = "default",
                name = "Default",
                bearerToken = "tok_default_123",
                toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir))
            )
            val workspaces = mapOf("default" to wsDefault)
            val oauth = OAuthManager(
                workspaceExists = { workspaces.containsKey(it) },
                workspaceNameOf = { workspaces[it]?.name ?: it }
            )

            application {
                ricogateMcpModule(
                    workspaces = workspaces,
                    oauthManager = oauth,
                    publicBaseUrlProvider = { "https://phone.tail.ts.net" }
                )
            }

            val noRedirectClient = createClient { followRedirects = false }
            val regResp = noRedirectClient.post("/w/ws_default/oauth/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"client_name":"Gemini Web","redirect_uris":["https://gemini.google.com/oauth/callback"]}""")
            }
            assertEquals(HttpStatusCode.Created, regResp.status)
            val clientId = Json.parseToJsonElement(regResp.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content

            val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
            val challenge = OAuthManager.computePkceS256(verifier)
            val redirectUri = "https://gemini.google.com/oauth/callback"

            val authResp = noRedirectClient.get(
                "/w/ws_default/oauth/authorize" +
                    "?response_type=code" +
                    "&client_id=${clientId.encodeURLParameter()}" +
                    "&redirect_uri=${redirectUri.encodeURLParameter()}" +
                    "&scope=${"mcp:write".encodeURLParameter()}" +
                    "&state=st_xyz_99" +
                    "&code_challenge=${challenge.encodeURLParameter()}" +
                    "&code_challenge_method=S256"
            )
            assertEquals(HttpStatusCode.OK, authResp.status)
            val html = authResp.bodyAsText()
            assertTrue(
                html.contains("/oauth/authorize/status"),
                "Consent HTML must poll /oauth/authorize/status so browser redirects automatically"
            )
            assertTrue(
                html.contains("/oauth/authorize/complete"),
                "Consent HTML must reference /oauth/authorize/complete"
            )
            val csp = authResp.headers["Content-Security-Policy"] ?: ""
            assertTrue(
                csp.contains("frame-ancestors 'none'") && csp.contains("nonce-"),
                "Consent HTML must include strict CSP with script nonce and frame-ancestors 'none', got: $csp"
            )

            val pending = oauth.listPendingRequests().single()
            val statusBefore = noRedirectClient.get("/w/ws_default/oauth/authorize/status?req_id=${pending.reqId}")
            assertEquals(HttpStatusCode.OK, statusBefore.status)
            assertEquals(
                "pending",
                Json.parseToJsonElement(statusBefore.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content
            )

            val decidedCode = oauth.decidePendingRequest(pending.reqId, approve = true)
            assertNotNull(decidedCode)

            val statusAfter = noRedirectClient.get("/w/ws_default/oauth/authorize/status?req_id=${pending.reqId}")
            assertEquals(HttpStatusCode.OK, statusAfter.status)
            assertEquals(
                "approved",
                Json.parseToJsonElement(statusAfter.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content
            )

            val completeResp = noRedirectClient.get("/w/ws_default/oauth/authorize/complete?req_id=${pending.reqId}")
            assertEquals(HttpStatusCode.Found, completeResp.status)
            val location = completeResp.headers[HttpHeaders.Location]
            assertNotNull(location, "Complete endpoint must return 302 Location redirect")
            val parsedLoc = URI(location!!)
            assertEquals("gemini.google.com", parsedLoc.host)
            val q = parseQueryParams(parsedLoc.rawQuery)
            assertEquals("st_xyz_99", q["state"])
            assertEquals("https://phone.tail.ts.net/w/ws_default", q["iss"])
            assertFalse(q["code"].isNullOrBlank(), "Redirect Location must carry authorization code")

            val tokResp = noRedirectClient.submitForm(
                url = "/w/ws_default/oauth/token",
                formParameters = Parameters.build {
                    append("grant_type", "authorization_code")
                    append("code", q["code"]!!)
                    append("client_id", clientId)
                    append("redirect_uri", redirectUri)
                    append("code_verifier", verifier)
                }
            )
            assertEquals(HttpStatusCode.OK, tokResp.status)
            val tokJson = Json.parseToJsonElement(tokResp.bodyAsText()).jsonObject
            assertFalse(tokJson["access_token"]?.jsonPrimitive?.content.isNullOrBlank())
        }

    @Test
    fun `bug1 oauth deny decision redirects via complete endpoint with access_denied`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val wsDefault = WorkspaceRuntime(
                id = "default",
                name = "Default",
                bearerToken = "tok_default_123",
                toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir))
            )
            val workspaces = mapOf("default" to wsDefault)
            val oauth = OAuthManager(
                workspaceExists = { workspaces.containsKey(it) },
                workspaceNameOf = { workspaces[it]?.name ?: it }
            )

            application {
                ricogateMcpModule(
                    workspaces = workspaces,
                    oauthManager = oauth,
                    publicBaseUrlProvider = { "https://phone.tail.ts.net" }
                )
            }

            val noRedirectClient = createClient { followRedirects = false }
            val regResp = noRedirectClient.post("/w/ws_default/oauth/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"client_name":"Gemini","redirect_uris":["https://gemini.google.com/oauth/callback"]}""")
            }
            val clientId = Json.parseToJsonElement(regResp.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content
            val challenge = OAuthManager.computePkceS256("verifier-deny-flow-12345678901234567890")
            val redirectUri = "https://gemini.google.com/oauth/callback"

            noRedirectClient.get(
                "/w/ws_default/oauth/authorize?response_type=code" +
                    "&client_id=${clientId.encodeURLParameter()}" +
                    "&redirect_uri=${redirectUri.encodeURLParameter()}" +
                    "&state=deny_state&code_challenge=${challenge.encodeURLParameter()}&code_challenge_method=S256"
            )
            val pending = oauth.listPendingRequests().single()
            assertNull(oauth.decidePendingRequest(pending.reqId, approve = false))

            val statusAfter = noRedirectClient.get("/w/ws_default/oauth/authorize/status?req_id=${pending.reqId}")
            assertEquals(HttpStatusCode.OK, statusAfter.status)
            assertEquals(
                "denied",
                Json.parseToJsonElement(statusAfter.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content
            )

            val completeResp = noRedirectClient.get("/w/ws_default/oauth/authorize/complete?req_id=${pending.reqId}")
            assertEquals(HttpStatusCode.Found, completeResp.status)
            val q = parseQueryParams(URI(completeResp.headers[HttpHeaders.Location]!!).rawQuery)
            assertEquals("access_denied", q["error"])
            assertEquals("deny_state", q["state"])
        }

    @Test
    fun `bug1 root protected resource authorization_servers matches root oauth-authorization-server issuer`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val wsDefault = WorkspaceRuntime(
                id = "default",
                name = "Default",
                bearerToken = "tok_default",
                toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir))
            )
            val workspaces = mapOf("default" to wsDefault)
            val oauth = OAuthManager(workspaceExists = { workspaces.containsKey(it) })

            application {
                ricogateMcpModule(
                    workspaces = workspaces,
                    oauthManager = oauth,
                    publicBaseUrlProvider = { "https://phone.tail.ts.net" }
                )
            }

            val pr = Json.parseToJsonElement(
                client.get("/.well-known/oauth-protected-resource").bodyAsText()
            ).jsonObject
            val authServer = pr["authorization_servers"]!!.jsonArray[0].jsonPrimitive.content

            val asMeta = Json.parseToJsonElement(
                client.get("/.well-known/oauth-authorization-server").bodyAsText()
            ).jsonObject
            val issuer = asMeta["issuer"]!!.jsonPrimitive.content

            assertEquals(
                authServer,
                issuer,
                "RFC 8414 issuer ($issuer) must match RFC 9728 authorization_servers[0] ($authServer) on root discovery"
            )
        }

    @Test
    fun `bug1 oauth authorize rejects invalid response_type and enforces workspace-bound clients`(@TempDir temp: Path) =
        testApplication {
            val dirA = Files.createDirectories(temp.resolve("default"))
            val dirB = Files.createDirectories(temp.resolve("notes"))
            val workspaces = mapOf(
                "default" to WorkspaceRuntime("default", "Default", "tok_a", toolRegistry = AndroidToolRegistry(PathGuard(dirA), DirectWorkspaceFs(dirA))),
                "ws_notes" to WorkspaceRuntime("ws_notes", "Notes", "tok_b", toolRegistry = AndroidToolRegistry(PathGuard(dirB), DirectWorkspaceFs(dirB)))
            )
            val oauth = OAuthManager(workspaceExists = { workspaces.containsKey(it) })

            application {
                ricogateMcpModule(workspaces = workspaces, oauthManager = oauth)
            }

            val regResp = client.post("/w/ws_notes/oauth/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"client_name":"Notes Client","redirect_uris":["https://gemini.google.com/cb"]}""")
            }
            assertEquals(HttpStatusCode.Created, regResp.status)
            val clientId = Json.parseToJsonElement(regResp.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content
            val challenge = OAuthManager.computePkceS256("verifier-workspace-bound-12345678901234")

            // Missing / invalid response_type must fail with 400
            val badRespType = client.get(
                "/w/ws_notes/oauth/authorize?response_type=token" +
                    "&client_id=${clientId.encodeURLParameter()}" +
                    "&redirect_uri=${"https://gemini.google.com/cb".encodeURLParameter()}" +
                    "&code_challenge=${challenge.encodeURLParameter()}&code_challenge_method=S256"
            )
            assertEquals(HttpStatusCode.BadRequest, badRespType.status)

            // Client registered on ws_notes must not authorize against default workspace
            val crossWsAuth = client.get(
                "/w/ws_default/oauth/authorize?response_type=code" +
                    "&client_id=${clientId.encodeURLParameter()}" +
                    "&redirect_uri=${"https://gemini.google.com/cb".encodeURLParameter()}" +
                    "&code_challenge=${challenge.encodeURLParameter()}&code_challenge_method=S256"
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                crossWsAuth.status,
                "Client registered on ws_notes must be rejected on ws_default"
            )
        }

    @Test
    fun `bug1 oauth register enforces sliding-window rate limiting with 429 and Retry-After`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val workspaces = mapOf(
                "default" to WorkspaceRuntime("default", "Default", "tok_a", toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir)))
            )
            val oauth = OAuthManager(workspaceExists = { workspaces.containsKey(it) })
            application { ricogateMcpModule(workspaces = workspaces, oauthManager = oauth) }

            var hitRateLimit = false
            var retryAfterHeader: String? = null
            repeat(30) { idx ->
                val resp = client.post("/w/ws_default/oauth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"client_name":"Spammer $idx","redirect_uris":["https://example.com/cb"]}""")
                }
                if (resp.status == HttpStatusCode.TooManyRequests) {
                    hitRateLimit = true
                    retryAfterHeader = resp.headers[HttpHeaders.RetryAfter]
                    return@repeat
                }
            }
            assertTrue(hitRateLimit, "OAuth registration endpoint must enforce rate limiting (HTTP 429)")
            assertNotNull(retryAfterHeader, "HTTP 429 response must include Retry-After header")
        }

    @Test
    fun `bug1 oauth authorize POST fallback approves with workspace bearer token and rejects bad token with 403`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val workspaces = mapOf(
                "default" to WorkspaceRuntime("default", "Default", "tok_secret_ws_1", toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir)))
            )
            val oauth = OAuthManager(workspaceExists = { workspaces.containsKey(it) })
            application { ricogateMcpModule(workspaces = workspaces, oauthManager = oauth) }

            val noRedirectClient = createClient { followRedirects = false }
            val clientId = Json.parseToJsonElement(
                noRedirectClient.post("/w/ws_default/oauth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"client_name":"Fallback Client","redirect_uris":["https://gemini.google.com/cb"]}""")
                }.bodyAsText()
            ).jsonObject["client_id"]!!.jsonPrimitive.content

            val challenge = OAuthManager.computePkceS256("fallback-verifier-12345678901234567890")
            noRedirectClient.get(
                "/w/ws_default/oauth/authorize?response_type=code" +
                    "&client_id=${clientId.encodeURLParameter()}" +
                    "&redirect_uri=${"https://gemini.google.com/cb".encodeURLParameter()}" +
                    "&state=fb1&code_challenge=${challenge.encodeURLParameter()}&code_challenge_method=S256"
            )
            val reqId = oauth.listPendingRequests().single().reqId

            val wrongToken = noRedirectClient.submitForm(
                url = "/w/ws_default/oauth/authorize",
                formParameters = Parameters.build {
                    append("req_id", reqId)
                    append("decision", "approve")
                    append("token", "wrong_token")
                }
            )
            assertEquals(HttpStatusCode.Forbidden, wrongToken.status)

            val rightToken = noRedirectClient.submitForm(
                url = "/w/ws_default/oauth/authorize",
                formParameters = Parameters.build {
                    append("req_id", reqId)
                    append("decision", "approve")
                    append("token", "tok_secret_ws_1")
                }
            )
            assertEquals(HttpStatusCode.Found, rightToken.status)
            val q = parseQueryParams(URI(rightToken.headers[HttpHeaders.Location]!!).rawQuery)
            assertFalse(q["code"].isNullOrBlank())
            assertEquals("fb1", q["state"])
        }

    @Test
    fun `bug1 oauth manager serializes and restores state and verifyBearer fails closed on invalid scope`() {
        val oauth1 = OAuthManager(workspaceExists = { it == "default" })
        val reg = oauth1.registerClient("Persisted Client", listOf("https://gemini.google.com/cb"))
        val verifier = "persist-verifier-12345678901234567890123"
        val pending = oauth1.createPendingAuthorization(
            workspaceId = "default",
            clientId = reg.clientId,
            redirectUri = "https://gemini.google.com/cb",
            scope = "mcp:read",
            state = "s1",
            codeChallenge = OAuthManager.computePkceS256(verifier),
            codeChallengeMethod = "S256"
        )
        val code = oauth1.decidePendingRequest(pending.reqId, approve = true)!!
        val tokens = oauth1.exchangeAuthorizationCode("default", code, reg.clientId, "https://gemini.google.com/cb", verifier)

        val serialized = oauth1.serializeState()
        assertFalse(serialized.contains(tokens.accessToken), "Serialized OAuth state must store hashed tokens only")

        val oauth2 = OAuthManager(workspaceExists = { it == "default" })
        oauth2.restoreState(serialized)
        assertNotNull(oauth2.getClient(reg.clientId), "Restored OAuthManager must retain registered clients")
        val verified = oauth2.verifyBearer(tokens.accessToken, "default")
        assertNotNull(verified, "Restored OAuthManager must verify previously issued access tokens")
        assertEquals(setOf("mcp:read"), verified!!.scopes)

        // Corrupted/invalid scope in persisted store must fail closed (never elevate to full 'mcp')
        val corrupted = serialized.replace("mcp:read", "invalid:admin_root")
        val oauthCorrupt = OAuthManager(workspaceExists = { it == "default" })
        oauthCorrupt.restoreState(corrupted)
        assertNull(
            oauthCorrupt.verifyBearer(tokens.accessToken, "default"),
            "verifyBearer must fail closed when a stored token has an invalid scope"
        )
    }

    @Test
    fun `bug2 tools list exposes non-empty inputSchema properties and required fields for all 14 android tools`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val workspaces = mapOf(
                "default" to WorkspaceRuntime(
                    id = "default",
                    name = "Default",
                    bearerToken = "tok_schema",
                    toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir))
                )
            )
            application {
                ricogateMcpModule(workspaces = workspaces, oauthManager = OAuthManager())
            }

            val resp = client.post("/w/ws_default/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok_schema")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            val tools = Json.parseToJsonElement(resp.bodyAsText())
                .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
            assertEquals(14, tools.size)

            val byName = tools.associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }
            for ((name, elem) in byName) {
                val schema = elem.jsonObject["inputSchema"]!!.jsonObject
                val props = schema["properties"]!!.jsonObject
                assertTrue(props.isNotEmpty(), "Tool '$name' must advertise non-empty inputSchema.properties")
            }

            val expectedRequired = mapOf(
                "file_outline" to setOf("path"),
                "search_files" to setOf("query"),
                "find_files" to setOf("pattern"),
                "write_files" to setOf("files"),
                "edit_files" to setOf("edits"),
                "delete_file" to setOf("path"),
                "move_file" to setOf("from", "to"),
                "git" to setOf("action"),
                "fetch_url" to setOf("url"),
                "batch_read" to setOf("calls"),
                "batch" to setOf("calls")
            )
            for ((toolName, reqSet) in expectedRequired) {
                val required = byName[toolName]!!.jsonObject["inputSchema"]!!.jsonObject["required"]
                    ?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet()
                assertEquals(reqSet, required, "Tool '$toolName' must declare required fields $reqSet")
            }
        }

    @Test
    fun `bug10 mcp server handles CORS preflight OPTIONS and attaches CORS headers`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val workspaces = mapOf(
                "default" to WorkspaceRuntime("default", "Default", "tok_cors", toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir)))
            )
            application { ricogateMcpModule(workspaces = workspaces, oauthManager = OAuthManager()) }

            val preflight = client.options("/w/ws_default/mcp") {
                header(HttpHeaders.Origin, "https://gemini.google.com")
                header(HttpHeaders.AccessControlRequestMethod, "POST")
                header(HttpHeaders.AccessControlRequestHeaders, "Authorization, Content-Type, Mcp-Session-Id")
            }
            assertTrue(
                preflight.status == HttpStatusCode.NoContent || preflight.status == HttpStatusCode.OK,
                "OPTIONS preflight must succeed with 204/200, got ${preflight.status}"
            )
            assertEquals("https://gemini.google.com", preflight.headers[HttpHeaders.AccessControlAllowOrigin])
            assertTrue(
                (preflight.headers[HttpHeaders.AccessControlAllowHeaders] ?: "").contains("Authorization", ignoreCase = true)
            )
            assertTrue(
                (preflight.headers[HttpHeaders.AccessControlExposeHeaders] ?: "").contains("Mcp-Session-Id", ignoreCase = true)
            )
        }

    @Test
    fun `bug10 mcp DELETE requires auth notifications return 202 oversized body returns 413 and GET aligns with capabilities`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val workspaces = mapOf(
                "default" to WorkspaceRuntime("default", "Default", "tok_proto", toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir)))
            )
            application { ricogateMcpModule(workspaces = workspaces, oauthManager = OAuthManager()) }

            // 1. Unauthenticated DELETE must return 401
            val unauthDel = client.delete("/w/ws_default/mcp")
            assertEquals(HttpStatusCode.Unauthorized, unauthDel.status, "Unauthenticated DELETE /mcp must return 401")

            // 2. Arbitrary JSON-RPC notification (no 'id') must return 202 Accepted
            val notifResp = client.post("/w/ws_default/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok_proto")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":42}}""")
            }
            assertEquals(HttpStatusCode.Accepted, notifResp.status, "JSON-RPC notifications without id must return 202")

            // 3. Oversized OAuth body (>64KB) must return 413 Payload Too Large
            val hugeBody = """{"client_name":"${"A".repeat(80_000)}","redirect_uris":["https://example.com/cb"]}"""
            val bigResp = client.post("/w/ws_default/oauth/register") {
                contentType(ContentType.Application.Json)
                setBody(hugeBody)
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, bigResp.status, "Oversized OAuth request must return 413")

            // 4. Unauthenticated GET /w/ws_default/mcp must require auth (401) when SSE/listChanged is enabled
            val initResp = client.post("/w/ws_default/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok_proto")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""")
            }
            val listChanged = Json.parseToJsonElement(initResp.bodyAsText())
                .jsonObject["result"]!!.jsonObject["capabilities"]!!.jsonObject["tools"]!!.jsonObject["listChanged"]!!
                .jsonPrimitive.content.toBoolean()
            val getUnauth = client.get("/w/ws_default/mcp")
            if (listChanged) {
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    getUnauth.status,
                    "When listChanged=true, GET /mcp must be routed and enforce auth (401), not 405"
                )
            }
        }

    @Test
    fun `bug4 WorkspaceRuntime readOnlyProvider toggles tools list and writes live without restarting server`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            var readOnlyFlag = true
            val reg = AndroidToolRegistry(
                pathGuard = PathGuard(defaultDir),
                workspaceFs = DirectWorkspaceFs(defaultDir),
                readOnlyProvider = { readOnlyFlag }
            )
            val ws = WorkspaceRuntime(
                id = "default",
                name = "Default",
                bearerToken = "tok_ro",
                readOnly = readOnlyFlag,
                toolRegistry = reg,
                readOnlyProvider = { readOnlyFlag }
            )
            application {
                ricogateMcpModule(workspaces = mapOf("default" to ws), oauthManager = OAuthManager())
            }

            suspend fun listToolNames(): List<String> {
                val resp = client.post("/w/ws_default/mcp") {
                    header(HttpHeaders.Authorization, "Bearer tok_ro")
                    contentType(ContentType.Application.Json)
                    setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
                }
                return Json.parseToJsonElement(resp.bodyAsText())
                    .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                    .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            }

            assertFalse("write_files" in listToolNames(), "Should start read-only")

            // Flip readOnlyFlag OFF while server stays running
            readOnlyFlag = false
            assertTrue(
                "write_files" in listToolNames(),
                "Turning readOnlyProvider OFF must expose write_files immediately without server restart"
            )
        }
}
