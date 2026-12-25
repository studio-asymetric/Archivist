package app.archivist

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.remember
import android.graphics.fonts.FontStyle
import android.graphics.Typeface
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/*
 * Google's standard parts in the manner of Studio Asymetric's apps: a calm grey page, white panels
 * divided by thin lines, one strong colour for the main action. Everything that is not an action or
 * a choice is a plain grey, with no tint, so the purple always means something.
 */
private val light = lightColorScheme(
    primary = Color(0xFF6A2BE0), onPrimary = Color.White,
    primaryContainer = Color(0xFFEBE3FD), onPrimaryContainer = Color(0xFF1C1038),
    secondaryContainer = Color(0xFFEBE3FD), onSecondaryContainer = Color(0xFF1C1038),
    background = Color(0xFFF5F5F5), onBackground = Color(0xFF1A1A1A),
    surface = Color(0xFFF5F5F5), onSurface = Color(0xFF1A1A1A),
    surfaceVariant = Color(0xFFE6E6E6), onSurfaceVariant = Color(0xFF616161),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFE6E6E6),
    surfaceTint = Color(0xFF808080), inverseSurface = Color(0xFF2E2E2E), inverseOnSurface = Color(0xFFF2F2F2),
    outline = Color(0xFFC8C8C8), outlineVariant = Color(0xFFDEDEDE),
)

private val dark = darkColorScheme(
    primary = Color(0xFFB99BFF), onPrimary = Color(0xFF12062B),
    primaryContainer = Color(0xFF352263), onPrimaryContainer = Color(0xFFEBE3FD),
    secondaryContainer = Color(0xFF352263), onSecondaryContainer = Color(0xFFEBE3FD),
    background = Color(0xFF121212), onBackground = Color.White,
    surface = Color(0xFF121212), onSurface = Color.White,
    surfaceVariant = Color(0xFF2C2C2C), onSurfaceVariant = Color(0xFFB0B0B0),
    surfaceContainerLowest = Color(0xFF1C1C1C), surfaceContainerLow = Color(0xFF1C1C1C), surfaceContainer = Color(0xFF1C1C1C),
    surfaceContainerHigh = Color(0xFF242424), surfaceContainerHighest = Color(0xFF2C2C2C),
    surfaceTint = Color(0xFF808080), inverseSurface = Color(0xFFE6E6E6), inverseOnSurface = Color(0xFF1A1A1A),
    outline = Color(0xFF4A4A4A), outlineVariant = Color(0xFF303030),
)

/**
 * One weight of the app's lettering. Numbers are always in Geist: the file holds only the digits,
 * so every other sign falls through to the headline face or to the phone's own font.
 */
private fun lettering(context: Context, weight: Int, headline: Boolean): FontFamily {
    fun face(id: Int, settings: String) = android.graphics.fonts.FontFamily.Builder(
        android.graphics.fonts.Font.Builder(context.resources, id).setFontVariationSettings(settings).setWeight(weight).build(),
    ).build()
    val builder = Typeface.CustomFallbackBuilder(face(R.font.geist_digits, "'wght' $weight"))
    if (headline) builder.addCustomFallback(face(R.font.strichpunkt_sans, "'wght' $weight, 'wdth' 100"))
    return FontFamily(builder.setSystemFallback("sans-serif").setStyle(FontStyle(weight, FontStyle.FONT_SLANT_UPRIGHT)).build())
}

/** Headlines carry the look; everything you read is in the phone's own font. */
private fun type(context: Context): Typography {
    val made = HashMap<Pair<Int, Boolean>, FontFamily>()
    fun TextStyle.own(headline: Boolean = false, weight: FontWeight? = null): TextStyle {
        val w = weight ?: fontWeight ?: FontWeight.Normal
        return copy(fontWeight = w, fontFamily = made.getOrPut(w.weight to headline) { lettering(context, w.weight, headline) })
    }
    return Typography().run {
        copy(
            displayLarge = displayLarge.own(true), displayMedium = displayMedium.own(true), displaySmall = displaySmall.own(true),
            headlineLarge = headlineLarge.own(true, FontWeight.Medium), headlineMedium = headlineMedium.own(true, FontWeight.Medium),
            headlineSmall = headlineSmall.own(true, FontWeight.Medium), titleLarge = titleLarge.own(true, FontWeight.Medium),
            titleMedium = titleMedium.own(), titleSmall = titleSmall.own(),
            bodyLarge = bodyLarge.own(), bodyMedium = bodyMedium.own(), bodySmall = bodySmall.own(),
            labelLarge = labelLarge.own(), labelMedium = labelMedium.own(), labelSmall = labelSmall.own(),
        )
    }
}

@Composable
fun ArchivistTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val type = remember { type(context) }
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) dark else light,
        typography = type,
        shapes = Shapes(medium = RoundedCornerShape(10.dp)),
        content = content,
    )
}
