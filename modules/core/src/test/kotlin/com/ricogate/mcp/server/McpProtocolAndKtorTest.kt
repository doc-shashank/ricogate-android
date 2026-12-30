package com.ricogate.mcp.server

import com.ricogate.mcp.auth.OAuthManager
import com.ricogate.mcp.security.CodedError
import com.ricogate.mcp.security.PathGuard
import com.ricogate.mcp.tools.AndroidToolRegistry
import com.ricogate.mcp.tools.DirectWorkspaceFs
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class McpProtocolAndKtorTest {

    @Test
    fun `transport route parser and protocol version negotiator match desktop contract`() {
        val wsRoute = McpProtocol.parseTransportRoute("/w/ws_default/mcp")
        assertNotNull(wsRoute)
        assertEquals("default", wsRoute!!.workspaceId)
        assertEquals("/mcp", wsRoute.canonicalPath)
        assertFalse(wsRoute.isLegacyRootRoute)

        val customWs = McpProtocol.parseTransportRoute("/w/ws_abc123/mcp")
        assertEquals("ws_abc123", customWs!!.workspaceId)

        val legacy = McpProtocol.parseTransportRoute("/mcp")
        assertEquals("default", legacy!!.workspaceId)
        assertTrue(legacy.isLegacyRootRoute)

        assertEquals("2025-11-25", McpProtocol.negotiateProtocolVersion("2025-11-25"))
        assertEquals("2024-11-05", McpProtocol.negotiateProtocolVersion("2024-11-05"))
        assertEquals("2025-11-25", McpProtocol.negotiateProtocolVersion("2026-06-01"))
        assertThrows(CodedError::class.java) {
            McpProtocol.negotiateProtocolVersion("1999-01-01")
        }
    }

    @Test
    fun `ktor MCP server handles RFC9728 401 initialize tools list and cross-workspace isolation`(@TempDir temp: Path) =
        testApplication {
            val defaultDir = Files.createDirectories(temp.resolve("default"))
            val notesDir = Files.createDirectories(temp.resolve("notes"))
            Files.writeString(defaultDir.resolve("README.md"), "# Phone Repo\n")
            Files.writeString(notesDir.resolve("todo.md"), "- buy milk\n")

            val wsDefault = WorkspaceRuntime(
                id = "default",
                name = "Default",
                bearerToken = "tok_default_secret",
                readOnly = false,
                toolRegistry = AndroidToolRegistry(PathGuard(defaultDir), DirectWorkspaceFs(defaultDir))
            )
            val wsNotes = WorkspaceRuntime(
                id = "ws_a1b2c3",
                name = "Notes",
                bearerToken = "tok_notes_secret",
                readOnly = true,
                toolRegistry = AndroidToolRegistry(PathGuard(notesDir), DirectWorkspaceFs(notesDir), readOnlyProvider = { true })
            )
            val workspaces = mapOf("default" to wsDefault, "ws_a1b2c3" to wsNotes)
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

            val unauth = client.post("/w/ws_default/mcp") {
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)
            val wwwAuth = unauth.headers[HttpHeaders.WWWAuthenticate] ?: ""
            assertTrue(wwwAuth.contains("resource_metadata="), "Expected RFC 9728 resource_metadata header, got: $wwwAuth")

            val prResp = client.get("/.well-known/oauth-protected-resource/w/ws_a1b2c3/mcp")
            assertEquals(HttpStatusCode.OK, prResp.status)
            assertTrue(prResp.bodyAsText().contains("https://phone.tail.ts.net/w/ws_a1b2c3"))

            val crossWs = client.post("/w/ws_a1b2c3/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok_default_secret")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, crossWs.status)

            val initResp = client.post("/w/ws_default/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok_default_secret")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""")
            }
            assertEquals(HttpStatusCode.OK, initResp.status)
            assertNotNull(initResp.headers["Mcp-Session-Id"])
            val initJson = Json.parseToJsonElement(initResp.bodyAsText()).jsonObject
            assertEquals("2025-11-25", initJson["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)

            val roListResp = client.post("/w/ws_a1b2c3/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok_notes_secret")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
            }
            assertEquals(HttpStatusCode.OK, roListResp.status)
            val toolNames = Json.parseToJsonElement(roListResp.bodyAsText())
                .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            assertTrue("read_files" in toolNames)
            assertFalse("write_files" in toolNames, "Read-only workspace must hide write_files")
            assertFalse("edit_files" in toolNames, "Read-only workspace must hide edit_files")
            assertFalse("execute_command" in toolNames, "Android must never expose execute_command")
        }
}
