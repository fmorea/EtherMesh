package com.fmorea.syncthing.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.fmorea.syncthing.util.LocalActivity
import com.fmorea.syncthing.util.LocalResources

/**
 * Exact design tokens extracted from Piattaforma Didattica Morea (https://fmorea.github.io/).
 */
object MoreaColors {
    val Crimson = Color(0xFFB00000)       // Signature Morea frame / brand accent (--cvv-accent)
    val CrimsonSoft = Color(0xFFFEE2E2)
    val CrimsonDark = Color(0xFF7F1D1D)

    val Blue = Color(0xFF2563EB)          // Primary CTA (.btn-primary)
    val BlueDark = Color(0xFF1D4ED8)      // Hover / active state
    val BlueDeep = Color(0xFF1E3A8A)      // On primary container
    val BlueTint = Color(0xFFEFF6FF)      // Highlight surface
    val BlueContainer = Color(0xFFDBEAFE) // Soft chip / audio panel
    val BlueBorder = Color(0xFFBFDBFE)

    val White = Color(0xFFFFFFFF)
    val Slate50 = Color(0xFFF8FAFC)
    val Slate100 = Color(0xFFF1F5F9)
    val Slate200 = Color(0xFFE2E8F0)
    val Slate300 = Color(0xFFCBD5E1)
    val Slate400 = Color(0xFF94A3B8)
    val Slate500 = Color(0xFF64748B)
    val Slate600 = Color(0xFF475569)
    val Slate700 = Color(0xFF334155)
    val Slate800 = Color(0xFF1E293B)
    val Slate900 = Color(0xFF0F172A)

    val Success = Color(0xFF059669)
    val SuccessBright = Color(0xFF10B981)
    val SuccessContainer = Color(0xFFD1FAE5)
    val SuccessBorder = Color(0xFFA7F3D0)
    val OnSuccessContainer = Color(0xFF065F46)

    val Error = Color(0xFFDC2626)
    val ErrorBright = Color(0xFFEF4444)
    val ErrorContainer = Color(0xFFFECACA)
    val ErrorSoft = Color(0xFFFEF2F2)
    val OnErrorContainer = Color(0xFF7F1D1D)
}

private val LightColorScheme = lightColorScheme(
    primary = MoreaColors.Blue,
    onPrimary = MoreaColors.White,
    primaryContainer = MoreaColors.BlueContainer,
    onPrimaryContainer = MoreaColors.BlueDeep,

    secondary = MoreaColors.Crimson,
    onSecondary = MoreaColors.White,
    secondaryContainer = MoreaColors.CrimsonSoft,
    onSecondaryContainer = MoreaColors.CrimsonDark,

    tertiary = MoreaColors.Success,
    onTertiary = MoreaColors.White,
    tertiaryContainer = MoreaColors.SuccessContainer,
    onTertiaryContainer = MoreaColors.OnSuccessContainer,

    error = MoreaColors.Error,
    onError = MoreaColors.White,
    errorContainer = MoreaColors.ErrorContainer,
    onErrorContainer = MoreaColors.OnErrorContainer,

    background = MoreaColors.Slate50,
    onBackground = MoreaColors.Slate900,
    surface = MoreaColors.White,
    onSurface = MoreaColors.Slate800,
    surfaceVariant = MoreaColors.Slate100,
    onSurfaceVariant = MoreaColors.Slate600,

    outline = MoreaColors.Slate300,
    outlineVariant = MoreaColors.Slate200
)

private val DarkColorScheme = LightColorScheme // Force light Morea visual style

@Composable
fun ApplicationTheme(
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val isDarkTheme = isSystemInDarkTheme()
    val colorScheme = if (isDarkTheme) DarkColorScheme else LightColorScheme

    val activity = context.findActivity()
    val resources = context.resources

    CompositionLocalProvider(
        LocalActivity provides activity,
        LocalResources provides resources
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}

private fun Context.findActivity(): Activity {
    var context = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    error("Context does not contain an Activity")
}
