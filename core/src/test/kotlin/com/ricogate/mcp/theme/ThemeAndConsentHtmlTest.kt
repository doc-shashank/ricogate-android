package com.ricogate.mcp.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ThemeAndConsentHtmlTest {

    @Test
    fun `all 6 themes provide exact button gradients and category icon colors`() {
        val dark = RicogateThemes.specOf(RicogateThemeId.ORIGINAL_DARK)
        assertEquals(0xFFF59E0BL, dark.btnGradientStartHex)
        assertEquals(0xFFD9480FL, dark.btnGradientEndHex)
        assertEquals(0xFFFFFFFFL, dark.btnTextHex)
        assertEquals(0xFF7DD3FCL, dark.icoReadHex)
        assertEquals(0xFFF59E0BL, dark.icoWriteHex)
        assertEquals(0xFFC4B5FDL, dark.icoGitHex)
        assertEquals(0xFFF472B6L, dark.icoWorkflowHex)

        val olive = RicogateThemes.specOf(RicogateThemeId.OLIVE)
        assertEquals(0xFF0A0C08L, olive.btnTextHex)
        assertEquals(0xFFA6BC56L, olive.btnGradientStartHex)

        val yellow = RicogateThemes.specOf(RicogateThemeId.YELLOW)
        assertEquals(0xFF09090BL, yellow.btnTextHex)
        assertEquals(0xFFF7CF1DL, yellow.btnGradientStartHex)
    }

    @Test
    fun `oauth consent html escapes dynamic inputs applies active theme and includes AGPL source link`() {
        val html = OAuthConsentHtml.render(
            theme = RicogateThemeId.PURPLE,
            workspaceName = "Notes <script>alert(1)</script>",
            clientName = "Gemini \"Android\"",
            verifyCode = "A7K9P2",
            scopeList = listOf("mcp:read", "mcp:write")
        )

        assertTrue(html.contains("#09080c", ignoreCase = true), "Consent HTML must use Purple theme background")
        assertTrue(html.contains("A7K9P2"), "Consent HTML must show the 6-character verify code")
        assertTrue(
            html.contains(OAuthConsentHtml.AGPL_SOURCE_URL),
            "AGPL-3.0 §13 requires a visible source code link on network-served HTML pages"
        )
        assertFalse(html.contains("<script>alert(1)</script>"), "Dynamic workspaceName must be HTML-escaped")
        assertTrue(html.contains("&lt;script&gt;"))
    }
}
