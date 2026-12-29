package com.ricogate.mcp.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import com.ricogate.mcp.theme.RicogateThemeId
import com.ricogate.mcp.theme.RicogateThemeSpec
import com.ricogate.mcp.theme.RicogateThemes

@Immutable
data class RicogatePalette(
    val id: RicogateThemeId,
    val isDark: Boolean,
    val bg: Color,
    val card: Color,
    val cardElevated: Color,
    val border: Color,
    val text: Color,
    val muted: Color,
    val gold: Color,
    val flame: Color,
    val btnGradientStart: Color,
    val btnGradientEnd: Color,
    val btnText: Color,
    val ok: Color,
    val err: Color,
    val icoRead: Color,
    val icoWrite: Color,
    val icoGit: Color,
    val icoWorkflow: Color,
    val radius: Dp,
    val radiusSm: Dp
) {
    val primaryButtonBrush: Brush
        get() = Brush.linearGradient(listOf(btnGradientStart, btnGradientEnd))

    val wordmarkBrush: Brush
        get() = Brush.horizontalGradient(listOf(gold, flame))

    val brandRuleBrush: Brush
        get() = Brush.horizontalGradient(listOf(flame, gold))

    companion object {
        fun fromSpec(spec: RicogateThemeSpec): RicogatePalette = RicogatePalette(
            id = spec.id,
            isDark = spec.isDark,
            bg = Color(spec.bgHex),
            card = Color(spec.cardHex),
            cardElevated = Color(spec.cardElevatedHex),
            border = Color(spec.borderHex),
            text = Color(spec.textHex),
            muted = Color(spec.mutedHex),
            gold = Color(spec.goldHex),
            flame = Color(spec.flameHex),
            btnGradientStart = Color(spec.btnGradientStartHex),
            btnGradientEnd = Color(spec.btnGradientEndHex),
            btnText = Color(spec.btnTextHex),
            ok = Color(spec.okHex),
            err = Color(spec.errHex),
            icoRead = Color(spec.icoReadHex),
            icoWrite = Color(spec.icoWriteHex),
            icoGit = Color(spec.icoGitHex),
            icoWorkflow = Color(spec.icoWorkflowHex),
            radius = spec.radiusDp.dp,
            radiusSm = spec.radiusSmDp.dp
        )
    }
}

val LocalRicogatePalette = staticCompositionLocalOf {
    RicogatePalette.fromSpec(RicogateThemes.specOf(RicogateThemeId.ORIGINAL_DARK))
}

/**
 * Typography tokens designed for Cinzel Decorative (brand wordmark),
 * Plus Jakarta Sans (UI), and JetBrains Mono (diffs, N|line, console).
 * Drop TTFs into `res/font/` to upgrade from system serif/sans/mono seamlessly.
 */
object RicogateFonts {
    val BrandDisplay: FontFamily = FontFamily.Serif
    val UiSans: FontFamily = FontFamily.SansSerif
    val CodeMono: FontFamily = FontFamily.Monospace
}

private val RicogateTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = RicogateFonts.BrandDisplay,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        letterSpacing = 2.6.sp
    ),
    titleMedium = TextStyle(
        fontFamily = RicogateFonts.UiSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = RicogateFonts.UiSans,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp
    ),
    labelSmall = TextStyle(
        fontFamily = RicogateFonts.CodeMono,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp
    )
)

fun Modifier.ricogateRadialGlow(palette: RicogatePalette): Modifier = this.drawBehind {
    drawRect(color = palette.bg)
    val glowRadius = size.width * 0.85f
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                palette.flame.copy(alpha = if (palette.isDark) 0.16f else 0.08f),
                palette.gold.copy(alpha = if (palette.isDark) 0.06f else 0.03f),
                Color.Transparent
            ),
            center = Offset(size.width * 0.5f, -size.height * 0.06f),
            radius = glowRadius
        ),
        radius = glowRadius,
        center = Offset(size.width * 0.5f, -size.height * 0.06f)
    )
}

fun Modifier.ricogateCardTopSheen(palette: RicogatePalette): Modifier = this.drawBehind {
    val sheenAlpha = if (palette.isDark) 0.08f else 0.4f
    drawLine(
        color = Color.White.copy(alpha = sheenAlpha),
        start = Offset(12f, 1f),
        end = Offset(size.width - 12f, 1f),
        strokeWidth = 1.5f
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun RicogateTheme(
    themeId: RicogateThemeId,
    content: @Composable () -> Unit
) {
    val palette = RicogatePalette.fromSpec(RicogateThemes.specOf(themeId))
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = palette.bg.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = palette.card.toArgb()
            val controller = WindowInsetsControllerCompat(window, view)
            controller.isAppearanceLightStatusBars = !palette.isDark
            controller.isAppearanceLightNavigationBars = !palette.isDark
        }
    }

    val colorScheme = if (palette.isDark) {
        darkColorScheme(
            primary = palette.gold,
            secondary = palette.flame,
            background = palette.bg,
            surface = palette.card,
            onPrimary = palette.btnText,
            onBackground = palette.text,
            onSurface = palette.text,
            error = palette.err
        )
    } else {
        lightColorScheme(
            primary = palette.gold,
            secondary = palette.flame,
            background = palette.bg,
            surface = palette.card,
            onPrimary = palette.btnText,
            onBackground = palette.text,
            onSurface = palette.text,
            error = palette.err
        )
    }

    CompositionLocalProvider(LocalRicogatePalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = RicogateTypography,
            content = content
        )
    }
}
