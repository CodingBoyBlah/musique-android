package app.musique.ui.components.bottomsheet.playback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BedtimeOff
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import app.musique.R
import app.musique.playback.SleepTimer
import app.musique.playback.SleepTimerState
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.bottomsheet.SheetTitle
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import javax.inject.Inject

@HiltViewModel
class SleepTimerViewModel @Inject constructor(val timer: SleepTimer) : ViewModel()

private val Durations = listOf(5, 10, 15, 30, 45, 60)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
/** Spotify's sleep timer sheet: a few durations, end of track, and turning it off. */
@Composable
fun SleepTimerBottomSheet(
    onDismiss: () -> Unit,
    viewModel: SleepTimerViewModel = hiltViewModel(),
) {
    val state by viewModel.timer.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state) {
        while (state is SleepTimerState.At) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val subtitle = when (val s = state) {
        is SleepTimerState.At -> {
            val left = ((s.endsAtMs - now).coerceAtLeast(0) + 59_999) / 60_000
            pluralStringResource(R.plurals.sleep_timer_minutes_left, left.toInt(), left.toInt())
        }
        SleepTimerState.EndOfTrack -> stringResource(R.string.sleep_timer_active_end_of_track)
        null -> null
    }

    MusiqueModalSheet(onDismissRequest = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp).navigationBarsPadding(),
        ) {
            SheetTitle(text = stringResource(R.string.sleep_timer), subtitle = subtitle)
            SheetActionGroup {
                Durations.forEachIndexed { index, minutes ->
                    if (index > 0) SheetDivider()
                    SheetActionRow(
                        label = pluralStringResource(R.plurals.sleep_timer_minutes, minutes, minutes),
                        icon = Icons.Rounded.Bedtime,
                        onClick = {
                            viewModel.timer.start(minutes)
                            onDismiss()
                        },
                    )
                }
                SheetDivider()
                SheetActionRow(
                    label = stringResource(R.string.sleep_timer_end_of_track),
                    icon = Icons.Rounded.MusicNote,
                    onClick = {
                        viewModel.timer.startEndOfTrack()
                        onDismiss()
                    },
                )
            }
            if (state != null) {
                SheetActionGroup {
                    SheetActionRow(
                        label = stringResource(R.string.sleep_timer_off),
                        icon = Icons.Rounded.BedtimeOff,
                        destructive = true,
                        onClick = {
                            viewModel.timer.cancel()
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}
