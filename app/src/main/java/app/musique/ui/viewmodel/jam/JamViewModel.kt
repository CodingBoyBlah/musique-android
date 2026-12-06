package app.musique.ui.viewmodel.jam

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.jam.Jam
import app.musique.core.jam.JamClient
import app.musique.core.jam.JamLinks
import app.musique.core.model.OutifyUri
import app.musique.core.spirc.SpircWrapper
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class JamBusy { Refreshing, Starting, Leaving, Kicking, Settings, Resolving }

/** Jam state and actions for every Jam surface: sheets, banners, cards and menus. */
@HiltViewModel
class JamViewModel @Inject constructor(
    private val client: JamClient,
    private val spirc: SpircWrapper,
) : ViewModel() {
    val jam: StateFlow<Jam?> = client.state
    val available: StateFlow<Boolean> = spirc.isUsableFlow

    private val _busy = MutableStateFlow<JamBusy?>(null)
    val busy: StateFlow<JamBusy?> = _busy.asStateFlow()

    private val localError = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = combine(client.lastError, localError) { native, local -> local ?: native }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun refresh() = launch(JamBusy.Refreshing) { client.current() }

    fun start() = launch(JamBusy.Starting) { client.start() }

    /**
     * "Start a Jam" from a playlist, album or song: plays it on this device, then opens the Jam
     * around it so guests hear and add to that queue.
     */
    fun startWith(contextUri: String?, trackUri: String? = null) = launch(JamBusy.Starting) {
        if (contextUri != null || trackUri != null) {
            spirc.load(
                contextUri?.let(OutifyUri::fromUriString),
                trackUri?.let(OutifyUri::fromUriString),
            )
        }
        client.start()
    }

    fun leave() = launch(JamBusy.Leaving) { client.leave() }

    fun kick(memberId: String) = launch(JamBusy.Kicking) { client.kick(memberId) }

    fun setGuestsCanControl(enabled: Boolean) = launch(JamBusy.Settings) { client.setGuestsCanControl(enabled) }

    fun setGuestVolumeControl(enabled: Boolean) = launch(JamBusy.Settings) { client.setGuestVolumeControl(enabled) }

    /** The owner's invite link, starting a Jam when there is none. */
    suspend fun inviteLink(): String? = perform(JamBusy.Starting) { client.invite() }

    /** The join token in a pasted link or scanned code, or null with [error] set. */
    suspend fun resolveToken(text: String, notJam: String): String? {
        val token = perform(JamBusy.Resolving) { JamLinks.resolve(text) }
        if (token == null && _busy.value == null && localError.value == null) localError.value = notJam
        return token
    }

    fun clearError() {
        localError.value = null
    }

    fun showError(message: String) {
        localError.value = message
    }

    private fun launch(busy: JamBusy, block: suspend () -> Unit) {
        viewModelScope.launch { perform(busy, block) }
    }

    private suspend fun <T> perform(busy: JamBusy, block: suspend () -> T): T? {
        if (!_busy.compareAndSet(null, busy)) return null
        localError.value = null
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            localError.value = error.message ?: error.javaClass.simpleName
            null
        } finally {
            _busy.value = null
        }
    }
}
