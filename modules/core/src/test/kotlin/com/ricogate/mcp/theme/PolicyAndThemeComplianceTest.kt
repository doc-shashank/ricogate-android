package com.ricogate.mcp.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class PolicyAndThemeComplianceTest {

    private fun resolveProjectRoot(): Path {
        var cur: Path? = Path.of("").toAbsolutePath()
        while (cur != null) {
            if (Files.exists(cur.resolve("settings.gradle.kts"))) return cur
            cur = cur.parent
        }
        return Path.of("").toAbsolutePath()
    }

    private fun resolveAppDir(): Path {
        val root = resolveProjectRoot()
        val grouped = root.resolve("modules/app")
        return if (Files.exists(grouped)) grouped else root.resolve("app")
    }

    @Test
    fun `play flavor manifests forbid restricted permissions and declare specialUse FGS`() {
        val appDir = resolveAppDir()
        val mainManifest = Files.readString(appDir.resolve("src/main/AndroidManifest.xml"))
        val playManifest = Files.readString(appDir.resolve("src/play/AndroidManifest.xml"))
        val combinedPlay = mainManifest + "\n" + playManifest

        val forbidden = listOf(
            "MANAGE_EXTERNAL_STORAGE",
            "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "REQUEST_INSTALL_PACKAGES",
            "FOREGROUND_SERVICE_DATA_SYNC"
        )
        for (perm in forbidden) {
            assertFalse(combinedPlay.contains(perm), "Play flavor manifest must NOT contain $perm")
        }

        assertTrue(combinedPlay.contains("android:foregroundServiceType=\"specialUse\""))
        assertTrue(combinedPlay.contains("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"))
        assertTrue(combinedPlay.contains("BIND_QUICK_SETTINGS_TILE"))
    }

    @Test
    fun `NOTICE preserves AGPL-3_0 and all required third-party open source attributions`() {
        val notice = Files.readString(resolveProjectRoot().resolve("NOTICE"))
        val required = listOf("AGPL-3.0", "Apache-2.0", "BSD-3-Clause", "Eclipse Distribution License", "SIL OFL 1.1", "Anh Phong")
        for (term in required) {
            assertTrue(notice.contains(term), "NOTICE must include attribution for $term")
        }
    }

    @Test
    fun `all 6 ricogate theme palettes match desktop dashboard style css tokens`() {
        val origDark = RicogateThemes.specOf(RicogateThemeId.ORIGINAL_DARK)
        assertTrue(origDark.isDark)
        assertEquals(0xFF0D0C0AL, origDark.bgHex)
        assertEquals(0xFF151311L, origDark.cardHex)
        assertEquals(0xFFF59E0BL, origDark.goldHex)
        assertEquals(0xFFEA580CL, origDark.flameHex)
        assertEquals(14, origDark.radiusDp)

        val origLight = RicogateThemes.specOf(RicogateThemeId.ORIGINAL_LIGHT)
        assertFalse(origLight.isDark)
        assertEquals(0xFFFAF7F2L, origLight.bgHex)
        assertEquals(0xFFFFFFFFL, origLight.cardHex)

        val olive = RicogateThemes.specOf(RicogateThemeId.OLIVE)
        assertEquals(0xFF090A09L, olive.bgHex)
        assertEquals(0xFFA3B856L, olive.goldHex)
        assertEquals(10, olive.radiusDp)

        val purple = RicogateThemes.specOf(RicogateThemeId.PURPLE)
        assertEquals(0xFF09080CL, purple.bgHex)
        assertEquals(0xFFB682FFL, purple.goldHex)
        assertEquals(14, purple.radiusDp)

        val blue = RicogateThemes.specOf(RicogateThemeId.BLUE)
        assertEquals(0xFF080A0EL, blue.bgHex)
        assertEquals(0xFF4DA6FFL, blue.goldHex)
        assertEquals(12, blue.radiusDp)

        val yellow = RicogateThemes.specOf(RicogateThemeId.YELLOW)
        assertEquals(0xFF09090BL, yellow.bgHex)
        assertEquals(0xFFF7CF1DL, yellow.goldHex)
        assertEquals(8, yellow.radiusDp)
    }
}
