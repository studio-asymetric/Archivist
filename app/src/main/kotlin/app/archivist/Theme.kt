package app.archivist

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalTextApi::class)
private fun cut(weight: FontWeight) = Font(
    R.font.strichpunkt_sans, weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight), FontVariation.width(100f)),
)

private val strichpunkt = FontFamily(cut(FontWeight.Normal), cut(FontWeight.Medium), cut(FontWeight.SemiBold), cut(FontWeight.Bold))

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

/** Headlines carry the look; everything you read is in the phone's own font. */
private val type = Typography().run {
    fun androidx.compose.ui.text.TextStyle.own(weight: FontWeight? = null) =
        copy(fontFamily = strichpunkt, fontWeight = weight ?: fontWeight)
    copy(
        displayLarge = displayLarge.own(), displayMedium = displayMedium.own(), displaySmall = displaySmall.own(),
        headlineLarge = headlineLarge.own(FontWeight.Medium), headlineMedium = headlineMedium.own(FontWeight.Medium),
        headlineSmall = headlineSmall.own(FontWeight.Medium), titleLarge = titleLarge.own(FontWeight.Medium),
    )
}

@Composable
fun ArchivistTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) dark else light,
    typography = type,
    shapes = Shapes(medium = RoundedCornerShape(10.dp)),
    content = content,
)
