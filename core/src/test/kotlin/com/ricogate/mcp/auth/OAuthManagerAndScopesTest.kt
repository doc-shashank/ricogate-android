package com.ricogate.mcp.auth

import com.ricogate.mcp.security.CodedError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OAuthManagerAndScopesTest {

    @Test
    fun `scope lattice parses validates and expands capabilities accurately`() {
        val def = McpScopes.parseScopes(null)
        assertTrue(def.ok)
        assertEquals(setOf("mcp"), def.scopes)
        assertTrue(McpScopes.scopeAllowsRead(def.scopes))
        assertTrue(McpScopes.scopeAllowsWrite(def.scopes))

        val readOnly = McpScopes.parseScopes("mcp:read")
        assertTrue(readOnly.ok)
        assertTrue(McpScopes.scopeAllowsRead(readOnly.scopes))
        assertFalse(McpScopes.scopeAllowsWrite(readOnly.scopes))
        assertFalse(McpScopes.scopeAllowsShell(readOnly.scopes))

        val invalid = McpScopes.parseScopes("mcp:read admin:root")
        assertFalse(invalid.ok)
        assertEquals(listOf("admin:root"), invalid.invalid)

        assertTrue(McpScopes.isScopeSubset(setOf("mcp:read"), setOf("mcp:write")))
        assertFalse(McpScopes.isScopeSubset(setOf("mcp:write"), setOf("mcp:read")))
    }

    @Test
    fun `discovery metadata matches RFC 9728 and RFC 8414 workspace-scoped format`() {
        val oauth = OAuthManager(
            version = "0.1.0",
            workspaceExists = { it == "default" || it == "ws_a1b2c3" },
            workspaceNameOf = { if (it == "ws_a1b2c3") "Phone Notes" else "Default Workspace" }
        )

        val pr = oauth.protectedResourceMetadata("https://phone.tail.ts.net", "/w/ws_a1b2c3/mcp")
        assertEquals("https://phone.tail.ts.net/w/ws_a1b2c3/mcp", pr.resource)
        assertEquals(listOf("https://phone.tail.ts.net/w/ws_a1b2c3"), pr.authorization_servers)
        assertTrue(pr.resource_name.contains("Phone Notes"))

        val asMeta = oauth.authorizationServerMetadata("https://phone.tail.ts.net", "ws_a1b2c3")
        assertEquals("https://phone.tail.ts.net/w/ws_a1b2c3", asMeta.issuer)
        assertEquals("https://phone.tail.ts.net/w/ws_a1b2c3/oauth/authorize", asMeta.authorization_endpoint)
        assertEquals("https://phone.tail.ts.net/w/ws_a1b2c3/oauth/token", asMeta.token_endpoint)
        assertEquals("https://phone.tail.ts.net/w/ws_a1b2c3/oauth/register", asMeta.registration_endpoint)
        assertEquals(listOf("S256"), asMeta.code_challenge_methods_supported)
        assertTrue(asMeta.authorization_response_iss_parameter_supported)
    }

    @Test
    fun `full PKCE S256 OAuth flow enforces single-use 60s code workspace isolation and revocation`() {
        var now = 10_000_000L
        val oauth = OAuthManager(
            workspaceExists = { it == "default" || it == "ws_notes" },
            workspaceNameOf = { it },
            nowMs = { now }
        )

        val client = oauth.registerClient(
            clientName = "Gemini Android",
            redirectUris = listOf("https://gemini.google.com/oauth/callback")
        )
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val challenge = OAuthManager.computePkceS256(verifier)

        val pending = oauth.createPendingAuthorization(
            workspaceId = "ws_notes",
            clientId = client.clientId,
            redirectUri = "https://gemini.google.com/oauth/callback",
            scope = "mcp:write",
            state = "xyz123",
            codeChallenge = challenge,
            codeChallengeMethod = "S256"
        )
        assertEquals(6, pending.verifyCode.length)

        val authCode = oauth.decidePendingRequest(pending.reqId, approve = true)
        assertNotNull(authCode)

        assertThrows(CodedError::class.java) {
            oauth.exchangeAuthorizationCode(
                workspaceId = "ws_notes",
                code = authCode!!,
                clientId = client.clientId,
                redirectUri = "https://gemini.google.com/oauth/callback",
                codeVerifier = "wrong-verifier-value"
            )
        }

        val tokens = oauth.exchangeAuthorizationCode(
            workspaceId = "ws_notes",
            code = authCode!!,
            clientId = client.clientId,
            redirectUri = "https://gemini.google.com/oauth/callback",
            codeVerifier = verifier
        )

        assertThrows(CodedError::class.java) {
            oauth.exchangeAuthorizationCode(
                workspaceId = "ws_notes",
                code = authCode,
                clientId = client.clientId,
                redirectUri = "https://gemini.google.com/oauth/callback",
                codeVerifier = verifier
            )
        }

        val okCtx = oauth.verifyBearer(tokens.accessToken, expectedWorkspaceId = "ws_notes")
        assertNotNull(okCtx)
        assertEquals("ws_notes", okCtx!!.workspaceId)
        assertEquals(setOf("mcp:write"), okCtx.scopes)
        assertNull(oauth.verifyBearer(tokens.accessToken, expectedWorkspaceId = "default"))

        val refreshed = oauth.refreshAccessToken("ws_notes", tokens.refreshToken, client.clientId)
        assertNotEquals(tokens.accessToken, refreshed.accessToken)
        assertNotNull(oauth.verifyBearer(refreshed.accessToken, expectedWorkspaceId = "ws_notes"))

        assertTrue(oauth.revokeWorkspace("ws_notes") >= 1)
        assertNull(oauth.verifyBearer(refreshed.accessToken, expectedWorkspaceId = "ws_notes"))

        val pending2 = oauth.createPendingAuthorization(
            workspaceId = "default",
            clientId = client.clientId,
            redirectUri = "https://gemini.google.com/oauth/callback",
            scope = "mcp:read",
            state = "s2",
            codeChallenge = challenge,
            codeChallengeMethod = "S256"
        )
        val expiredCode = oauth.decidePendingRequest(pending2.reqId, approve = true)!!
        now += 61_000L
        assertThrows(CodedError::class.java) {
            oauth.exchangeAuthorizationCode(
                workspaceId = "default",
                code = expiredCode,
                clientId = client.clientId,
                redirectUri = "https://gemini.google.com/oauth/callback",
                codeVerifier = verifier
            )
        }
    }
}
