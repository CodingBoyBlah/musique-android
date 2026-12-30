package app.musique.core.spirc

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import app.musique.core.Session
import app.musique.core.SessionCallback
import app.musique.core.jam.JamClient
import app.musique.core.jam.JamException
import app.musique.data.repository.SettingsRepository
import app.musique.data.repository.CollectionSyncCoordinator
import app.musique.playback.PlaybackStateHolder
import app.musique.playback.model.getSpeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "SpircController"

/** Upper bound for [SpircController.restartAndAwaitReady]. */
private const val RESTART_TIMEOUT_MS = 30_000L
private const val RECOVERY_WINDOW_MS = 15 * 60_000L
private const val FIRST_RECOVERY_DELAY_MS = 15_000L
private const val MAX_RECOVERY_DELAY_MS = 5 * 60_000L

/**
 * Owns the spirc lifecycle.
 */
@Singleton
class SpircController @Inject constructor(
    private val session: Session,
    private val spirc: SpircWrapper,
    private val playbackStateHolder: PlaybackStateHolder,
    private val settingsRepository: SettingsRepository,
    private val jam: JamClient,
    private val collectionSync: CollectionSyncCoordinator,
    @ApplicationContext private val context: Context,
) {
    private val _state = MutableStateFlow(SpircState.Stopped)

    /** Current lifecycle state of the Connect runtime. */
    val state: StateFlow<SpircState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)

    /** Reason of the last failure, or `null` when the last attempt succeeded. */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var bufferCallbacksRegistered = false
    private var transferPreferencesJob: Job? = null
    private var liveSettingsJob: Job? = null
    private var recoveryJob: Job? = null

    /**
     * A rebuild that gave up (no network, Spotify unreachable) used to leave playback dead until
     * the app was restarted. Keep retrying with backoff, and right away when a network comes
     * back; the native side resumes what was playing.
     */
    private fun startRecovery() {
        if (recoveryJob != null) return
        recoveryJob = spirc.scope.launch {
            var backoff = FIRST_RECOVERY_DELAY_MS
            var recoveryStartedAt: Long? = null
            state.collectLatest { current ->
                if (current == SpircState.Ready) {
                    backoff = FIRST_RECOVERY_DELAY_MS
                    recoveryStartedAt = null
                }
                if (current == SpircState.Rebuilding || current == SpircState.Failed) {
                    if (recoveryStartedAt == null) recoveryStartedAt = SystemClock.elapsedRealtime()
                }
                if (current != SpircState.Failed) return@collectLatest
                val deadline = checkNotNull(recoveryStartedAt) + RECOVERY_WINDOW_MS
                if (SystemClock.elapsedRealtime() + backoff >= deadline) return@collectLatest
                Log.w(TAG, "runtime failed, retrying in ${backoff / 1000} s")
                delay(backoff)
                if (SystemClock.elapsedRealtime() >= deadline) return@collectLatest
                backoff = (backoff * 2).coerceAtMost(MAX_RECOVERY_DELAY_MS)
                recoverIfFailed("auto recovery")
            }
        }
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        try {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var defaultNetwork: Network? = null
                private var validated = false
                private var lostDefault = false

                override fun onAvailable(network: Network) {
                    val switched = defaultNetwork != null && defaultNetwork != network
                    defaultNetwork = network
                    validated = false
                    if (lostDefault || switched) {
                        lostDefault = false
                        runCatching { Spirc.onNetworkChanged() }
                        recoverIfFailed("default network available")
                    }
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (network != defaultNetwork) return
                    val wasValidated = validated
                    validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (validated && !wasValidated) {
                        runCatching { Spirc.onNetworkChanged() }
                        recoverIfFailed("default network validated")
                    }
                }

                override fun onLost(network: Network) {
                    if (network != defaultNetwork) return
                    defaultNetwork = null
                    lostDefault = true
                }
            })
        } catch (error: RuntimeException) {
            Log.w(TAG, "Cannot watch the network for recovery", error)
        }
    }

    private fun recoverIfFailed(reason: String) {
        spirc.scope.launch {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val network = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            if (_state.value == SpircState.Failed && network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) {
                restart(reason)
            }
        }
    }

    fun start() {
        startRecovery()
        if (transferPreferencesJob == null) {
            transferPreferencesJob = spirc.scope.launch {
                settingsRepository.playbackSettings
                    .map { it.autoTransfer to it.smartTransfer }
                    .distinctUntilChanged()
                    .collect { (auto, smart) -> Spirc.setTransferPreferences(auto, smart) }
            }
        }
        if (liveSettingsJob == null) {
            liveSettingsJob = spirc.scope.launch {
                settingsRepository.playbackSettings
                    .map {
                        listOf(
                            it.gapless,
                            it.normalizeAudio,
                            it.bitrate,
                            it.crossfadeMillis,
                            it.deviceName,
                            it.connectEnabled,
                        )
                    }
                    .distinctUntilChanged()
                    .collect {
                        if (_state.value == SpircState.Ready) {
                            val current = settingsRepository.playbackSettings.first()
                            Spirc.updateSettings(
                                gapless = current.gapless,
                                normalisation = current.normalizeAudio,
                                bitrateSpeed = current.bitrate.getSpeed(),
                                crossfadeMillis = current.crossfadeMillis,
                                deviceName = current.deviceName,
                                connectEnabled = current.connectEnabled,
                            )
                        }
                    }
            }
        }
        try {
            jam.initialize()
        } catch (error: JamException) {
            Log.w(TAG, "Jam listener registration failed", error)
        }
        session.initializeSession(object : SessionCallback {
            override fun onInitialized() {
                spirc.scope.launch {
                    initializeSpirc()
                }
            }

            override fun onShutdown() {
                // Catalog session reconnects never interrupt the independent native playback engine.
                if (_state.value != SpircState.Ready) {
                    updateState(SpircState.Rebuilding)
                }
            }

            override fun onRestarting() {
                if (_state.value != SpircState.Ready) {
                    updateState(SpircState.Rebuilding)
                }
            }

            override fun onRestarted() {
                // Cancel any sleeping pre-login recovery backoff in CollectionSyncCoordinator so
                // the freshly authenticated catalog session activates UserProfileCache, Library,
                // and ConnectPlaybackMonitor immediately.
                collectionSync.pause()
                finishRuntimeInitialization()
            }

            override fun onCollectionChanged(sessionJson: String) {
                collectionSync.onInvalidation(sessionJson)
            }

            override fun onCollectionDelta(changesJson: String) {
                collectionSync.onDelta(changesJson)
            }

            override fun onFailed(reason: String) {
                Log.e(TAG, "spirc failed: $reason")
                _lastError.value = reason
                if (_state.value != SpircState.Ready) {
                    updateState(SpircState.Failed)
                }
            }
        })
    }

    /**
     * Applies current playback settings to the native engine and refreshes network pools.
     */
    fun restart(reason: String = "requested") {
        if (_state.value != SpircState.Ready) {
            updateState(SpircState.Rebuilding)
        }

        spirc.scope.launch {
            _lastError.value = null

            val settings = settingsRepository.playbackSettings.first()
            Spirc.setTransferPreferences(settings.autoTransfer, settings.smartTransfer)
            Spirc.setConnectEnabled(settings.connectEnabled)

            if (!Spirc.requestRestart(
                    reason,
                    settings.gapless,
                    settings.normalizeAudio,
                    settings.bitrate.getSpeed(),
                    settings.crossfadeMillis,
                    settings.deviceName,
                    settings.autoTransfer,
                )
            ) {
                Log.e(TAG, "restart request was rejected")
                if (_state.value != SpircState.Ready) {
                    updateState(SpircState.Failed)
                }
            } else {
                updateState(SpircState.Ready)
            }
        }
    }

    /**
     * Requests a restart and suspends until the runtime is usable again.
     */
    suspend fun restartAndAwaitReady(
        reason: String = "retry",
        timeoutMs: Long = RESTART_TIMEOUT_MS,
    ): Boolean {
        restart(reason)

        val settled = withTimeoutOrNull(timeoutMs.milliseconds) {
            state.first { it == SpircState.Ready || it == SpircState.Failed }
        }

        return settled == SpircState.Ready
    }

    private suspend fun initializeSpirc() {
        val settings = settingsRepository.playbackSettings.first()
        Spirc.setTransferPreferences(settings.autoTransfer, settings.smartTransfer)
        Spirc.setConnectEnabled(settings.connectEnabled)

        updateState(SpircState.Starting)

        Spirc.initializeSpirc(object : SpircInitializationCallback {
            override fun initialized() {
                registerCallbacks()
                finishRuntimeInitialization { activateAndTransfer() }
            }

            override fun failed() {
                Log.e(TAG, "spirc initialization failed")
                updateState(SpircState.Failed)
            }

        }, settings.gapless, settings.normalizeAudio, settings.bitrate.getSpeed(), settings.crossfadeMillis, settings.deviceName)
    }

    /**
     * Registers the native playback callbacks once per process.
     */
    private fun registerCallbacks() {
        if (bufferCallbacksRegistered) return
        bufferCallbacksRegistered = true

        Spirc.bufferCallback(object : SpircBufferCallback {
            override fun started() {
                playbackStateHolder.setBuffering(true)
            }

            override fun stopped() {
                playbackStateHolder.setBuffering(false)
            }

        })

        Spirc.deviceCallback(object : SpircDeviceCallback {
            override fun becameActive() {
                spirc.scope.launch {
                    if (spirc.isUsable && spirc.connectPlayback.snapshot.value?.isRemote != true) {
                        playbackStateHolder.setActiveDevice(true)
                        spirc.startPlaybackService()
                    }
                }
            }

            override fun becameInactive() {
                // A teardown or bounced Dealer can send this before the next roster arrives.
            }

            override fun volumeChanged(volume: Int) {
                //volumeController.onRemoteVolumeChanged(volume)
            }
        })
    }

    /**
     * Cold startup and reconnects both restore modes before exposing a usable
     * runtime. Direct JNI setters seed Rust's load options even while the Kotlin
     * wrapper is still gated, without clearing the saved queue or rewriting prefs.
     */
    private fun finishRuntimeInitialization(afterReady: suspend () -> Unit = {}) {
        spirc.scope.launch {
            try {
                restorePlaybackModes(
                    shuffleEnabled = settingsRepository.shuffleEnabled,
                    repeatMode = settingsRepository.repeatMode,
                    applyShuffle = Spirc::shuffle,
                    applyRepeat = Spirc::repeat,
                ) { repeat ->
                    playbackStateHolder.setRepeatMode(repeat)
                    updateState(SpircState.Ready)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Failed to restore playback modes", error)
                _lastError.value = error.message
                updateState(SpircState.Failed)
                return@launch
            }
            collectionSync.resume()
            afterReady()
        }
    }

    private suspend fun activateAndTransfer() {
        val transferred = try {
            withContext(Dispatchers.IO) { Spirc.automaticTransfer() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Skipping startup transfer: could not check Connect playback", error)
            return
        }
        if (!transferred) {
            Log.d(TAG, "Skipping startup transfer: disabled, unavailable, or remote playback is protected")
            return
        }
        spirc.startPlaybackService()
        // Native device callbacks publish actual activation, not request acceptance.
    }

    private fun updateState(state: SpircState) {
        if (!state.isUsable) collectionSync.pause()
        if (_state.value == state) return

        Log.i(TAG, "state ${_state.value} -> $state")
        _state.value = state
        spirc.onStateChanged(state)
    }
}

/**
 * Lifecycle of the Connect runtime.
 */
enum class SpircState {
    /** Nothing is running. */
    Stopped,

    /** First startup is in progress. */
    Starting,

    /** Runtime is usable; playback commands are accepted. */
    Ready,

    /** Runtime is being rebuilt; playback commands are dropped. */
    Rebuilding,

    /** Initialization or the last rebuild gave up. */
    Failed;

    /** Whether playback commands can be forwarded right now. */
    val isUsable: Boolean
        get() = this == Ready
}
