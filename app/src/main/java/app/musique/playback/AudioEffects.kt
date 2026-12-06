package app.musique.playback

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.media.audiofx.Equalizer
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** The one audio session every AudioTrack of this app plays in, so effects follow the music. */
object AudioSession {
    @Volatile
    private var id = AudioManager.AUDIO_SESSION_ID_GENERATE

    fun id(context: Context): Int {
        if (id == AudioManager.AUDIO_SESSION_ID_GENERATE) synchronized(this) {
            if (id == AudioManager.AUDIO_SESSION_ID_GENERATE) {
                id = (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
            }
        }
        return id
    }
}

data class EqualizerState(
    val available: Boolean = false,
    val enabled: Boolean = false,
    /** Selected built-in preset, or -1 for the user's own band levels. */
    val preset: Int = -1,
    val presets: List<String> = emptyList(),
    /** Centre frequency of each band in Hz. */
    val bandHz: List<Int> = emptyList(),
    /** Current level of each band in millibels. */
    val levels: List<Int> = emptyList(),
    val minLevel: Int = -1500,
    val maxLevel: Int = 1500,
)

/**
 * Spotify's equalizer, on Android's platform Equalizer bound to Musique's audio session. Also
 * announces the session, so system or third-party equalizers (MIUI, Wavelet) can attach too.
 */
@Singleton
class AudioEffects @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
) {
    private object Keys {
        val ENABLED = booleanPreferencesKey("eq_enabled")
        val PRESET = intPreferencesKey("eq_preset")
        val LEVELS = stringPreferencesKey("eq_levels")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var equalizer: Equalizer? = null
    private var started = false

    val state: Flow<EqualizerState> = dataStore.data.map { prefs ->
        val eq = equalizer ?: return@map EqualizerState()
        val bands = eq.numberOfBands.toInt()
        val range = eq.bandLevelRange
        val preset = prefs[Keys.PRESET] ?: -1
        val stored = prefs[Keys.LEVELS]?.split(',')?.mapNotNull { it.toIntOrNull() }
        EqualizerState(
            available = true,
            enabled = prefs[Keys.ENABLED] ?: false,
            preset = preset,
            presets = (0 until eq.numberOfPresets).map { eq.getPresetName(it.toShort()) },
            bandHz = (0 until bands).map { eq.getCenterFreq(it.toShort()) / 1000 },
            levels = if (preset >= 0) presetLevels(eq, preset)
            else stored?.takeIf { it.size == bands } ?: List(bands) { 0 },
            minLevel = range[0].toInt(),
            maxLevel = range[1].toInt(),
        )
    }.distinctUntilChanged()

    /** Creates the equalizer and keeps it in step with the saved settings. Idempotent. */
    fun start() {
        if (started) return
        started = true
        val session = AudioSession.id(context)
        equalizer = try {
            Equalizer(0, session)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Equalizer unavailable on this device", error)
            null
        }
        context.sendBroadcast(Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
            putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
            putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
        })
        scope.launch { state.collect(::apply) }
    }

    private fun apply(state: EqualizerState) {
        val eq = equalizer ?: return
        try {
            state.levels.forEachIndexed { band, level ->
                eq.setBandLevel(band.toShort(), level.coerceIn(state.minLevel, state.maxLevel).toShort())
            }
            eq.enabled = state.enabled
        } catch (error: RuntimeException) {
            Log.w(TAG, "Cannot apply equalizer settings", error)
        }
    }

    fun setEnabled(enabled: Boolean) = edit { it[Keys.ENABLED] = enabled }

    fun selectPreset(preset: Int) = edit { it[Keys.PRESET] = preset }

    /** Moving a band switches to the user's own curve, starting from what was showing. */
    fun setBand(current: EqualizerState, band: Int, level: Int) = edit { prefs ->
        val levels = current.levels.toMutableList().also { if (band in it.indices) it[band] = level }
        prefs[Keys.PRESET] = -1
        prefs[Keys.LEVELS] = levels.joinToString(",")
    }

    fun reset(current: EqualizerState) = edit { prefs ->
        prefs[Keys.PRESET] = -1
        prefs[Keys.LEVELS] = List(current.levels.size) { 0 }.joinToString(",")
    }

    private fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        scope.launch { dataStore.edit(block) }
    }

    private fun presetLevels(eq: Equalizer, preset: Int): List<Int> {
        // The platform only reports a preset's curve by applying it.
        return try {
            eq.usePreset(preset.toShort())
            (0 until eq.numberOfBands).map { eq.getBandLevel(it.toShort()).toInt() }
        } catch (error: RuntimeException) {
            List(eq.numberOfBands.toInt()) { 0 }
        }
    }

    private companion object {
        const val TAG = "AudioEffects"
    }
}
