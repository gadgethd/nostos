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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import dev.nostos.core.Appearance
import dev.nostos.core.Preferences

val Ink = Color(0xff183956)
val Sun = Color(0xfff4ac70)
val Night = Color(0xff102538)
val Foam = Color(0xfffaf4e6)

private val Light = lightColorScheme(
    primary = Color(0xff214b70), onPrimary = Color.White,
    primaryContainer = Color(0xffdce9f4), onPrimaryContainer = Color(0xff112f49),
    secondary = Color(0xff49657a), onSecondary = Color.White,
    secondaryContainer = Color(0xffe5ebef), onSecondaryContainer = Ink,
    tertiary = Color(0xff8e4a1e), onTertiary = Color.White,
    tertiaryContainer = Color(0xffffe6cf), onTertiaryContainer = Color(0xff643112),
    surface = Color(0xfff8f7f3), background = Color(0xfff8f7f3),
    onSurface = Color(0xff162c3f), onBackground = Color(0xff162c3f),
    surfaceVariant = Color(0xffe4e7e6), onSurfaceVariant = Color(0xff526272),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xfff4f3ee),
    surfaceContainer = Color(0xffeeeee9), surfaceContainerHigh = Color(0xffe9e9e4),
    surfaceContainerHighest = Color(0xffe2e4e1), surfaceBright = Color.White,
    surfaceDim = Color(0xffe1e3df), outline = Color(0xff74828a), outlineVariant = Color(0xffd7dbdc),
    inverseSurface = Color(0xff1d3447), inverseOnSurface = Color(0xfff5f4ef)
)
private val Dark = darkColorScheme(
    primary = Color(0xffa9d0ef), onPrimary = Color(0xff0c3254),
    primaryContainer = Color(0xff234661), onPrimaryContainer = Color(0xffe3f1fc),
    secondary = Color(0xffbad0e2), onSecondary = Color(0xff17314a),
    secondaryContainer = Color(0xff263b4c), onSecondaryContainer = Color(0xffd2e5f7),
    tertiary = Sun, onTertiary = Color(0xff432509), tertiaryContainer = Color(0xff573820),
    onTertiaryContainer = Color(0xffffe4cf),
    surface = Color(0xff101b26), background = Color(0xff101b26),
    onSurface = Color(0xffe6edf3), onBackground = Color(0xffe6edf3),
    surfaceVariant = Color(0xff2b3d4d), onSurfaceVariant = Color(0xffafbdca),
    surfaceContainerLowest = Color(0xff192a3b), surfaceContainerLow = Color(0xff152331),
    surfaceContainer = Color(0xff1d2e3e), surfaceContainerHigh = Color(0xff26384a),
    surfaceContainerHighest = Color(0xff324557), surfaceBright = Color(0xff384b5f),
    surfaceDim = Color(0xff0c1620), outline = Color(0xff8495a4), outlineVariant = Color(0xff354757)
)
private val type = Typography(
    headlineLarge = TextStyle(fontFamily = FontFamily.Serif, fontSize = 36.sp, lineHeight = 44.sp, letterSpacing = (-.7).sp),
    headlineMedium = TextStyle(fontFamily = FontFamily.Serif, fontSize = 29.sp, lineHeight = 36.sp, letterSpacing = (-.4).sp),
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
            isAppearanceLightNavigationBars = !dark && !overlay
        }
    }
    CompositionLocalProvider(LocalDark provides dark, LocalContentColor provides scheme.onSurface) {
        MaterialTheme(colorScheme = scheme, typography = type, content = content)
    }
}

fun Modifier.readingWidth() = widthIn(max = 760.dp).fillMaxWidth()
