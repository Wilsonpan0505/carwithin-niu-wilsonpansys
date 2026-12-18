package com.example.carwithin.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = NiuColors.BrandDeep,
    onPrimary = NiuColors.HeroText,
    secondary = Color(0xFF007867),
    onSecondary = Color.White,
    tertiary = NiuColors.BrandDeep,
    primaryContainer = NiuColors.PrimarySurface,
    onPrimaryContainer = NiuColors.PrimaryText,
    secondaryContainer = NiuColors.PositiveSurface,
    onSecondaryContainer = NiuColors.PositiveText,
    background = NiuColors.LightBackground,
    onBackground = NiuColors.LightText,
    surface = NiuColors.LightSurface,
    surfaceVariant = NiuColors.LightSurfaceVariant,
    onSurface = NiuColors.LightText,
    onSurfaceVariant = NiuColors.LightSupport,
    outline = NiuColors.LightOutline,
    outlineVariant = NiuColors.LightOutlineVariant,
    error = NiuColors.Error,
    errorContainer = NiuColors.ErrorSurface,
    onErrorContainer = NiuColors.ErrorText,
)

private val Dark = darkColorScheme(
    primary = NiuColors.BrandLight,
    onPrimary = NiuColors.DarkPrimaryText,
    secondary = NiuColors.DarkSecondary,
    onSecondary = NiuColors.DarkOnSecondary,
    tertiary = Color(0xFF80CEFF),
    primaryContainer = NiuColors.DarkPrimarySurface,
    onPrimaryContainer = NiuColors.DarkOnPrimarySurface,
    secondaryContainer = NiuColors.DarkSecondarySurface,
    onSecondaryContainer = NiuColors.DarkOnSecondarySurface,
    background = NiuColors.DarkBackground,
    onBackground = NiuColors.DarkText,
    surface = NiuColors.DarkSurface,
    surfaceVariant = NiuColors.DarkSurfaceVariant,
    onSurface = NiuColors.DarkText,
    onSurfaceVariant = NiuColors.DarkSupport,
    outline = NiuColors.DarkOutline,
    outlineVariant = NiuColors.DarkOutlineVariant,
    error = NiuColors.DarkError,
    errorContainer = NiuColors.DarkErrorSurface,
    onErrorContainer = NiuColors.DarkErrorText,
)

@Composable
fun CarWithinTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Dark,
        typography = Typography,
        content = content,
    )
}
