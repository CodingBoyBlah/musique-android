package app.musique.ui.screens.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.playback.model.RepeatMode
import app.musique.ui.theme.LocalNowPlayingPalette
import app.musique.ui.theme.MusiqueColors

@Composable
internal fun ShuffleButton(shuffling: Boolean, smart: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val accent = LocalNowPlayingPalette.current.accent
    Box {
        PlayerIconButton(
            Icons.Rounded.Shuffle,
            stringResource(when {
                smart -> R.string.queue_smart_shuffle
                shuffling -> R.string.common_shuffle
                else -> R.string.queue_shuffle_off
            }),
            onClick,
            tint = if (shuffling || smart) accent else MusiqueColors.textPrimary,
            enabled = enabled,
        )
        if (smart) {
            Icon(Icons.Rounded.AutoAwesome, null, tint = accent,
                modifier = Modifier.align(Alignment.TopEnd).offset(x = (-4).dp, y = 3.dp).size(13.dp))
        }
    }
}

@Composable
internal fun RepeatButton(mode: RepeatMode, onClick: () -> Unit) {
    PlayerIconButton(
        if (mode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
        stringResource(when (mode) {
            RepeatMode.NONE -> R.string.queue_repeat_off
            RepeatMode.ALL -> R.string.queue_repeat_all
            RepeatMode.ONE -> R.string.queue_repeat_one
        }),
        onClick,
        tint = if (mode == RepeatMode.NONE) MusiqueColors.textPrimary else LocalNowPlayingPalette.current.accent,
    )
}
