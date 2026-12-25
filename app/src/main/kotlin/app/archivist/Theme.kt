package app.archivist

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight

@OptIn(ExperimentalTextApi::class)
private val strichpunkt = FontFamily(
    Font(R.font.strichpunkt_sans, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500), FontVariation.width(100f))),
)

/** Google's standard look, with Strichpunkt Sans for the big headlines and purple for actions. */
@Composable
fun ArchivistTheme(content: @Composable () -> Unit) {
    val colours = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFFCDB5FF), onPrimary = Color(0xFF35008A))
    } else {
        lightColorScheme(primary = Color(0xFF6A2BE0), onPrimary = Color.White)
    }
    val standard = Typography()
    val type = standard.copy(
        headlineLarge = standard.headlineLarge.copy(fontFamily = strichpunkt, fontWeight = FontWeight.Medium),
        headlineMedium = standard.headlineMedium.copy(fontFamily = strichpunkt, fontWeight = FontWeight.Medium),
    )
    MaterialTheme(colorScheme = colours, typography = type, content = content)
}
