package app.musique.ui.screens.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import app.musique.R
import app.musique.playback.AudioEffects
import app.musique.playback.EqualizerState
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class EqualizerViewModel @Inject constructor(val effects: AudioEffects) : ViewModel() {
    init {
        effects.start()
    }
}

private fun hzLabel(hz: Int): String = if (hz >= 1000) "${hz / 1000}k" else "$hz"

/** Spotify's equalizer: on/off, presets, and a slider per band. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerSheet(onDismiss: () -> Unit, viewModel: EqualizerViewModel = hiltViewModel()) {
    val state by viewModel.effects.state.collectAsState(initial = EqualizerState())
    MusiqueModalSheet(onDismissRequest = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 20.dp).navigationBarsPadding(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SheetTitle(text = stringResource(R.string.settings_equalizer), modifier = Modifier.weight(1f))
                Switch(
                    checked = state.enabled,
                    enabled = state.available,
                    onCheckedChange = { viewModel.effects.setEnabled(it) },
                )
            }
            if (!state.available) {
                Text(
                    stringResource(R.string.equalizer_unavailable),
                    style = MusiqueType.cardSubtitle,
                    color = MusiqueColors.textSecondary,
                )
                return@Column
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                state.presets.forEachIndexed { index, name ->
                    FilterChip(
                        selected = state.preset == index,
                        enabled = state.enabled,
                        onClick = { viewModel.effects.selectPreset(index) },
                        label = { Text(name) },
                    )
                }
            }
            state.bandHz.forEachIndexed { band, hz ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${hzLabel(hz)} Hz",
                        style = MusiqueType.cardSubtitle,
                        color = MusiqueColors.textSecondary,
                        modifier = Modifier.width(64.dp),
                    )
                    Slider(
                        value = state.levels.getOrElse(band) { 0 }.toFloat(),
                        onValueChange = { viewModel.effects.setBand(state, band, it.toInt()) },
                        valueRange = state.minLevel.toFloat()..state.maxLevel.toFloat(),
                        enabled = state.enabled,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "%+d dB".format(state.levels.getOrElse(band) { 0 } / 100),
                        style = MusiqueType.cardSubtitle,
                        color = MusiqueColors.textSecondary,
                        modifier = Modifier.width(52.dp),
                    )
                }
            }
            TextButton(
                onClick = { viewModel.effects.reset(state) },
                enabled = state.enabled,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.equalizer_reset)) }
        }
    }
}
