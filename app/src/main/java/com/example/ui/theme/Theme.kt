package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private val BanglaScribeDarkColorScheme = darkColorScheme(
    primary = TealPrimary,
    onPrimary = ObsidianBg,
    primaryContainer = TealDeep,
    onPrimaryContainer = TealSoft,
    secondary = AmberWarning,
    onSecondary = ObsidianBg,
    secondaryContainer = AmberDeep,
    onSecondaryContainer = AmberWarning,
    tertiary = CoralLive,
    onTertiary = TextPrimary,
    tertiaryContainer = CoralDeep,
    onTertiaryContainer = CoralLive,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SurfaceLow,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceMid,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = SurfaceLow,
    surfaceContainer = SurfaceMid,
    surfaceContainerHigh = SurfaceHigh,
    outline = BorderHairline,
    outlineVariant = SurfaceHigh,
    error = CoralLive,
    onError = TextPrimary,
    errorContainer = CoralDeep,
    onErrorContainer = CoralLive
)

private val BanglaScribeShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun BanglaScribeTheme(content: @Composable () -> Unit) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = false
            insetsController.isAppearanceLightNavigationBars = false
        }
    }

    MaterialTheme(
        colorScheme = BanglaScribeDarkColorScheme,
        typography = BanglaScribeTypography,
        shapes = BanglaScribeShapes,
        content = content
    )
}
