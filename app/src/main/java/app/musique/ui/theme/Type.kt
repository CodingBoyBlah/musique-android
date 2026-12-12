package app.musique.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.musique.R

/**
 * Google Sans Flex, the face Cider for Android is set in (OFL). One static file per weight,
 * cut from the variable font at opsz 18 with rounding off. The variable file with
 * `variationSettings` rendered every weight at its default 400 on device, which is why bold
 * titles and lyrics came out thin.
 */
val SansFamily = FontFamily(
    Font(R.font.google_sans_flex_400, FontWeight.Normal),
    Font(R.font.google_sans_flex_500, FontWeight.Medium),
    Font(R.font.google_sans_flex_600, FontWeight.SemiBold),
    Font(R.font.google_sans_flex_700, FontWeight.Bold),
    Font(R.font.google_sans_flex_800, FontWeight.ExtraBold),
)

/** Tabular figures keep timers and durations from jittering. */
private const val Tabular = "tnum"

private fun sans(
    size: Int,
    weight: FontWeight,
    lineHeight: Int,
    tracking: Double = 0.0,
    features: String? = null,
) = TextStyle(
    fontFamily = SansFamily,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = tracking.em,
    fontFeatureSettings = features,
)

/**
 * The Musique type scale, one style per role. Use these directly in new UI;
 * [musiqueTypography] maps them onto Material roles so existing screens pick up Google Sans too.
 */
object MusiqueType {
    /** Tab page titles: Home, Library, Search. */
    val largeTitle = sans(34, FontWeight.Bold, 40, -0.025)
    /** Title shown in a collapsed top bar. */
    val barTitle = sans(18, FontWeight.SemiBold, 22, -0.012)
    /** Section headers such as "Recently Played". */
    val sectionTitle = sans(22, FontWeight.SemiBold, 27, -0.018)
    /** Album, playlist and Now Playing titles. */
    val heroTitle = sans(24, FontWeight.SemiBold, 30, -0.02)
    /** Artist page name over the portrait. */
    val artistName = sans(34, FontWeight.Bold, 40, -0.025)
    /** Now Playing artist and album subtitles. */
    val heroSubtitle = sans(18, FontWeight.Normal, 23)
    /** Titles on cards and grid tiles. */
    val cardTitle = sans(15, FontWeight.Medium, 20)
    val cardSubtitle = sans(13, FontWeight.Normal, 17)
    /** Small uppercase label above a card title. */
    val eyebrow = sans(12, FontWeight.Medium, 15, 0.01)
    val rowTitle = sans(16, FontWeight.Medium, 21, -0.008)
    val rowSubtitle = sans(14, FontWeight.Normal, 18)
    val body = sans(15, FontWeight.Normal, 21)
    val button = sans(16, FontWeight.Medium, 20)
    val navLabel = sans(14, FontWeight.SemiBold, 17, -0.006)
    val caption = sans(12, FontWeight.Medium, 16, 0.01)
    /** Durations, scrubber times, counts. */
    val timestamp = sans(12, FontWeight.Medium, 16, 0.01, Tabular)
    val rowDuration = sans(13, FontWeight.Normal, 17, 0.0, Tabular)
    /** Synced lyric line. Measure every line at this size so lines never re-wrap when lit. */
    val lyricLine = sans(30, FontWeight.Bold, 37, -0.01)
    val lyricBackground = sans(21, FontWeight.Bold, 27)
    val lyricTranslation = sans(14, FontWeight.Medium, 19)
    /** Mini player text. */
    val miniTitle = sans(15, FontWeight.SemiBold, 19, -0.012)
    val miniSubtitle = sans(13, FontWeight.Normal, 17)
}

fun musiqueTypography(): Typography = Typography(
    displayLarge = sans(52, FontWeight.Bold, 58, -0.02),
    displayMedium = sans(42, FontWeight.Bold, 48, -0.02),
    displaySmall = sans(36, FontWeight.Bold, 42, -0.015),
    headlineLarge = MusiqueType.largeTitle,
    headlineMedium = sans(28, FontWeight.Bold, 34, -0.01),
    headlineSmall = MusiqueType.heroTitle,
    titleLarge = MusiqueType.sectionTitle,
    titleMedium = sans(17, FontWeight.Medium, 22),
    titleSmall = MusiqueType.cardTitle,
    bodyLarge = MusiqueType.rowTitle.copy(fontWeight = FontWeight.Normal),
    bodyMedium = MusiqueType.rowSubtitle,
    bodySmall = MusiqueType.cardSubtitle,
    labelLarge = MusiqueType.button,
    labelMedium = MusiqueType.caption,
    labelSmall = sans(11, FontWeight.Medium, 14, 0.02),
)
