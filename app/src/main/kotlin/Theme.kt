package app.windbro

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp

val Vazirmatn = FontFamily(
    Font(R.font.vazirmatn_regular, FontWeight.Normal),
    Font(R.font.vazirmatn_semibold, FontWeight.SemiBold),
    Font(R.font.vazirmatn_extrabold, FontWeight.ExtraBold),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF2DD4BF),
    onPrimary = Color(0xFF04211C),
    secondary = Color(0xFF38BDF8),
    background = Color(0xFF0B1220),
    surface = Color(0xFF131C2E),
    surfaceVariant = Color(0xFF1B2740),
    onBackground = Color(0xFFE6EDF7),
    onSurface = Color(0xFFE6EDF7),
    onSurfaceVariant = Color(0xFF9FB0C7),
    error = Color(0xFFF87171),
    outline = Color(0xFF2A3A57),
    primaryContainer = Color(0xFF134E4A),
    onPrimaryContainer = Color(0xFFCCFBF1),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0D9488),
    onPrimary = Color.White,
    secondary = Color(0xFF0284C7),
    background = Color(0xFFF2F6FB),
    surface = Color.White,
    surfaceVariant = Color(0xFFE4ECF6),
    onBackground = Color(0xFF0F1B2D),
    onSurface = Color(0xFF0F1B2D),
    onSurfaceVariant = Color(0xFF4B5E78),
    error = Color(0xFFDC2626),
    outline = Color(0xFFC3D2E6),
    primaryContainer = Color(0xFFCCFBF1),
    onPrimaryContainer = Color(0xFF04211C),
)

@Composable
fun WindBroTheme(lang: String, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val typography = Typography(
        headlineLarge = TextStyle(
            fontFamily = Vazirmatn, fontWeight = FontWeight.ExtraBold, fontSize = 32.sp
        ),
        headlineMedium = TextStyle(
            fontFamily = Vazirmatn, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp
        ),
        titleLarge = TextStyle(
            fontFamily = Vazirmatn, fontWeight = FontWeight.SemiBold, fontSize = 20.sp
        ),
        titleMedium = TextStyle(
            fontFamily = Vazirmatn, fontWeight = FontWeight.SemiBold, fontSize = 16.sp
        ),
        bodyLarge = TextStyle(fontFamily = Vazirmatn, fontSize = 16.sp),
        bodyMedium = TextStyle(fontFamily = Vazirmatn, fontSize = 14.sp),
        bodySmall = TextStyle(fontFamily = Vazirmatn, fontSize = 12.sp),
        labelLarge = TextStyle(
            fontFamily = Vazirmatn, fontWeight = FontWeight.SemiBold, fontSize = 14.sp
        ),
    )
    CompositionLocalProvider(
        LocalLayoutDirection provides if (lang == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr
    ) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            typography = typography,
            content = content,
        )
    }
}
