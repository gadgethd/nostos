package dev.nostos.ui

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import dev.nostos.core.Appearance
import dev.nostos.core.Preferences

val Ink = Color(0xff163553)
val Night = Color(0xff171618)
val Foam = Color(0xfffaf5ed)
val Sun = Color(0xffffb979)

private val Light = lightColorScheme(
    primary = Color(0xff94400e), onPrimary = Color.White,
    primaryContainer = Color(0xfff9e4d3), onPrimaryContainer = Color(0xff45230f),
    secondary = Color(0xff795743), onSecondary = Color.White,
    secondaryContainer = Color(0xfff1dfd2), onSecondaryContainer = Color(0xff39251c),
    tertiary = Color(0xff27674f), tertiaryContainer = Color(0xffffe7c6), onTertiaryContainer = Color(0xff6e3203),
    background = Color(0xfffaf7f3), onBackground = Color(0xff211d1b),
    surface = Color(0xfffaf7f3), onSurface = Color(0xff211d1b),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color(0xfff0ebe6),
    surfaceContainerHigh = Color(0xffede7e1), surfaceContainerHighest = Color(0xffe6dfd9),
    surfaceVariant = Color(0xffebe5df), onSurfaceVariant = Color(0xff625b56),
    outline = Color(0xff90867e), outlineVariant = Color(0xffe4dfd9), surfaceTint = Color.Transparent
)
private val Dark = darkColorScheme(
    primary = Sun, onPrimary = Color(0xff291506),
    primaryContainer = Color(0xff422b1e), onPrimaryContainer = Color(0xfffff5eb),
    secondary = Color(0xffffcb99), onSecondary = Color(0xff2b1608),
    secondaryContainer = Color(0xff463024), onSecondaryContainer = Color(0xfffff4ed),
    tertiary = Color(0xff86dbb1), tertiaryContainer = Color(0xff3c2a1b), onTertiaryContainer = Color(0xffffcd9d),
    background = Color(0xff030303), onBackground = Color(0xfffafafa),
    surface = Color(0xff030303), onSurface = Color(0xfffafafa),
    surfaceContainerLowest = Color(0xff1f1f21), surfaceContainerLow = Color(0xff19191b), surfaceContainer = Color(0xff222225),
    surfaceContainerHigh = Color(0xff29292b), surfaceContainerHighest = Color(0xff373739),
    surfaceVariant = Color(0xff303033), onSurfaceVariant = Color(0xffb3b3bb),
    outline = Color(0xff8f8f98), outlineVariant = Color(0xff39393b), surfaceTint = Color.Transparent,
    error = Color(0xffffab91), errorContainer = Color(0xff462521), onErrorContainer = Color(0xffffd8ce)
)

private val type = Typography(
    headlineLarge = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.SemiBold, lineHeight = 39.sp, letterSpacing = (-.7).sp),
    headlineMedium = TextStyle(fontSize = 27.sp, fontWeight = FontWeight.SemiBold, lineHeight = 34.sp, letterSpacing = (-.4).sp),
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, lineHeight = 28.sp),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Medium, lineHeight = 24.sp),
    titleSmall = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium, lineHeight = 21.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    labelSmall = TextStyle(fontSize = 11.sp, letterSpacing = .5.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp)
)

val LocalDark = staticCompositionLocalOf { false }
val colors: ColorScheme @Composable get() = MaterialTheme.colorScheme
val fonts: Typography @Composable get() = MaterialTheme.typography

@Composable
fun NostosTheme(prefs: Preferences, overlay: Boolean = false, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = when (prefs.appearance) {
        Appearance.System -> isSystemInDarkTheme()
        Appearance.Light -> false
        Appearance.Dark -> true
    }
    val scheme = if (prefs.dynamic) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (dark) Dark else Light
    val view = LocalView.current
    SideEffect {
        val window = (context as? Activity)?.window
        if (window != null) WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark && !overlay
            isAppearanceLightNavigationBars = !dark
        }
    }
    CompositionLocalProvider(LocalDark provides dark, LocalContentColor provides scheme.onSurface) {
        MaterialTheme(colorScheme = scheme, typography = type, content = content)
    }
}

fun Modifier.readingWidth() = widthIn(max = 760.dp).fillMaxWidth()

/** A sheet has its own window. Keep its icon contrast when the theme changes while it is open. */
@Composable
internal fun SheetSystemBars() {
    val view = LocalView.current
    val dark = LocalDark.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}
