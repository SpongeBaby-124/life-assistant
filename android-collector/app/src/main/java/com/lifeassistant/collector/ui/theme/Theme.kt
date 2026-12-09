package com.lifeassistant.collector.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/** 统一语义色，供各页面状态标签、边框与渐变卡片使用（支持浅色/深色主题自适应）。 */
object AppPalette {
    val IndigoStart = Color(0xFF3B5BDB)
    val IndigoEnd = Color(0xFF5C7CFA)
    val Success = Color(0xFF0CA678)
    val SuccessSoft = Color(0xFFE6FCF5)
    val Warning = Color(0xFFE67700)
    val WarningSoft = Color(0xFFFFF4E6)
    val Danger = Color(0xFFE03131)
    val DangerSoft = Color(0xFFFFF5F5)
    val BorderLight = Color(0xFFE7ECF5)
    val BorderDark = Color(0xFF273042)

    @Composable
    fun successSoft(): Color = if (isSystemInDarkTheme()) Color(0xFF123326) else SuccessSoft

    @Composable
    fun successOnSoft(): Color = if (isSystemInDarkTheme()) Color(0xFF63E6BE) else Color(0xFF087F5B)

    @Composable
    fun warningSoft(): Color = if (isSystemInDarkTheme()) Color(0xFF3A2810) else WarningSoft

    @Composable
    fun warningOnSoft(): Color = if (isSystemInDarkTheme()) Color(0xFFFFB84D) else Warning

    @Composable
    fun dangerSoft(): Color = if (isSystemInDarkTheme()) Color(0xFF3F191C) else DangerSoft

    @Composable
    fun dangerOnSoft(): Color = if (isSystemInDarkTheme()) Color(0xFFFF8787) else Danger
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF3B5BDB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEDF2FF),
    onPrimaryContainer = Color(0xFF1D358F),
    secondary = Color(0xFF495057),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE9ECEF),
    onSecondaryContainer = Color(0xFF212529),
    tertiary = Color(0xFF0CA678),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE6FCF5),
    onTertiaryContainer = Color(0xFF087F5B),
    error = Color(0xFFE03131),
    errorContainer = Color(0xFFFFE3E3),
    onErrorContainer = Color(0xFF8C1D18),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF1A1F2C),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1F2C),
    surfaceVariant = Color(0xFFEDF0F7),
    onSurfaceVariant = Color(0xFF5C667A),
    outlineVariant = Color(0xFFE2E8F2)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8EA8FF),
    onPrimary = Color(0xFF0F205C),
    primaryContainer = Color(0xFF24346B),
    onPrimaryContainer = Color(0xFFDCE4FF),
    secondary = Color(0xFFB4BFCE),
    secondaryContainer = Color(0xFF252D3D),
    onSecondaryContainer = Color(0xFFE1E7F0),
    tertiary = Color(0xFF51CF66),
    tertiaryContainer = Color(0xFF153B2B),
    onTertiaryContainer = Color(0xFFB2F2BB),
    error = Color(0xFFFF8787),
    errorContainer = Color(0xFF4F1B1D),
    onErrorContainer = Color(0xFFFFD6D6),
    background = Color(0xFF0E1117),
    onBackground = Color(0xFFE9EEF7),
    surface = Color(0xFF161B24),
    onSurface = Color(0xFFE9EEF7),
    surfaceVariant = Color(0xFF202736),
    onSurfaceVariant = Color(0xFF9AA5BA),
    outlineVariant = Color(0xFF283142)
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium)
)

@Composable
fun LifeAssistantTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context.findActivity()
            if (activity != null) {
                val controller = WindowCompat.getInsetsController(activity.window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = AppTypography,
        content = content
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
