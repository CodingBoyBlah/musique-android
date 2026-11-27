package app.musique.ui.lyrics

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.musique.ui.theme.SansFamily

/**
 * Lyric type, set like Cider: every line at one size and one heavy weight, so distance is carried
 * only by light (opacity and blur), never by scale. Line height is 1.26x, as on desktop.
 */
object LyricType {
    /** Main lines: 800, about 30sp. Every line is measured at this size so it never re-wraps when lit. */
    val line = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.01).em,
    )

    /** Background and secondary vocals: 700, smaller. */
    val background = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 26.5.sp,
        letterSpacing = (-0.005).em,
    )
}
