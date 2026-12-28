package com.github.darel919.net2share.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp

private val lightPalette = lightColorScheme(
    primary = Color(0xFF006B5F),
    onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF755844),
    tertiary = Color(0xFF9D4E19),
    background = Color(0xFFFFF8F3),
    surface = Color(0xFFFFF8F3),
)

private val darkPalette = darkColorScheme(
    primary = Color(0xFF82D8C7),
    onPrimary = Color(0xFF00382F),
    secondary = Color(0xFFE5C1A7),
    tertiary = Color(0xFFFFB68E),
    background = Color(0xFF101412),
    surface = Color(0xFF101412),
)

private val appTypography = Typography().let { base ->
    base.copy(bodyMedium = base.bodyMedium.copy(fontSize = 16.sp, lineHeight = 24.sp))
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun Net2ShareTheme(
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val darkTheme = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && darkTheme -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
        darkTheme -> darkPalette
        else -> lightPalette
    }

    MaterialTheme(
        colorScheme = colors,
        typography = appTypography,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
