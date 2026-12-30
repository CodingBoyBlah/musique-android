package app.musique.core.connect

import app.musique.core.SpClient
import app.musique.core.model.toPlayableAudio
import app.musique.data.metadata.Metadata
import app.musique.data.repository.CollectionSessionState
import app.musique.playback.PlaybackStateHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

private const val LOCAL_OWNERSHIP_GRACE_MS = 60_000L
private const val LOCAL_POLL_INTERVAL_MS = 2_000L
private const val REMOTE_POLL_INTERVAL_MS = 750L

/** Samples native Dealer cache only. Metadata never stalls ownership/transport updates. */
@Singleton
class ConnectPlaybackMonitor @Inject constructor(
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val client: SpClient,
    private val json: Json,
    private val metadata: Metadata,
    private val sessions: CollectionSessionState,
    private val holder: PlaybackStateHolder,
) {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val _snapshot = MutableStateFlow<ConnectPlayback?>(null)
    val snapshot: StateFlow<ConnectPlayback?> = _snapshot.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private var started = false
    private var localOwnershipExpiry: Job? = null
    private var retainLocalPlayback: () -> Boolean = { false }
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private val commandMutex = Mutex()

    fun start(ready: StateFlow<Boolean>, retainLocalPlayback: () -> Boolean = { false }) {
        if (started) return
        started = true
        this.retainLocalPlayback = retainLocalPlayback
        scope.launch {
            var lastAccount: String? = null
            combine(ready, sessions.current) { usable, lease -> usable to lease }
                .collectLatest { (usable, lease) ->
                    if (!usable) {
                        invalidateSnapshot()
                        return@collectLatest
                    }
                    val account = lease?.session?.accountId
                    clear(keepLocalPlayback = account == null || lastAccount == null || account == lastAccount)
                    if (lease == null) return@collectLatest
                    lastAccount = account
                    var polls = 0
                    SpotifyAppGuard.announcePhoneName(context)
                    while (isActive) {
                        // now and then, find the official Spotify app on this phone (SpotifyAppGuard)
                        if (polls++ % 60 == 0) try {
                            val roster = withContext(Dispatchers.IO) {
                                json.decodeFromString<app.musique.core.model.DevicesResponse>(requireNotNull(client.getDevices()))
                            }
                            SpotifyAppGuard.updatePeer(context, roster.devices, roster.localDeviceId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                        }
                        val readEpoch = epoch.get()
                        try {
                            val next = withContext(Dispatchers.IO) {
                                json.decodeFromString<ConnectPlayback>(requireNotNull(client.getConnectPlayback()))
                            }
                            currentCoroutineContext().ensureActive()
                            if (!ready.value || readEpoch != epoch.get() || sessions.current.value != lease
                                || next.target.session != lease.session) {
                                delay(LOCAL_POLL_INTERVAL_MS)
                                continue
                            } else if (!next.isLocal && !next.isRemote && holder.localPlaybackAllowed) {
                                clear(keepLocalPlayback = true)
                            } else {
                                val prev = _snapshot.value
                                if (prev == null || prev.target.deviceId != next.target.deviceId || prev.uri != next.uri
                                    || prev.playing != next.playing) {
                                    android.util.Log.i("ConnectState", "device=${next.deviceName} (${next.target.deviceId.take(8)}) local=${next.isLocal} uri=${next.uri} playing=${next.playing}")
                                }
                                publish(next, readEpoch)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            if (ready.value && sessions.current.value == lease && readEpoch == epoch.get()) {
                                clear(keepLocalPlayback = true)
                            }
                        }
                        delay(if (_snapshot.value?.isRemote == true) REMOTE_POLL_INTERVAL_MS else LOCAL_POLL_INTERVAL_MS)
                    }
                }
        }
        scope.launch {
            hydrateConnectMetadata(snapshot, holder, resolve = { uri ->
                withContext(Dispatchers.IO) {
                    if (uri.startsWith("spotify:track:")) {
                        metadata.getTrackMetadata(listOf(uri)).firstOrNull()?.toPlayableAudio()
                    } else {
                        metadata.getEpisodeMetadata(uri)?.toPlayableAudio()
                    }
                }
            }, onFailure = { error -> android.util.Log.w("ConnectPlayback", "Now-playing metadata lookup failed; will retry", error) })
        }
    }

    @Synchronized
    private fun invalidateSnapshot() {
        epoch.incrementAndGet()
        _snapshot.value = null
        _error.value = null
    }

    @Synchronized
    private fun publish(next: ConnectPlayback, readEpoch: Long) {
        if (epoch.get() != readEpoch) return
        localOwnershipExpiry?.cancel()
        localOwnershipExpiry = null
        val prev = _snapshot.value
        val unchangedLocal = prev != null &&
            next.isLocal && prev.isLocal &&
            prev.target == next.target &&
            prev.uri == next.uri &&
            prev.playing == next.playing &&
            prev.buffering == next.buffering &&
            prev.shuffle == next.shuffle &&
            prev.repeatContext == next.repeatContext &&
            prev.repeatTrack == next.repeatTrack &&
            prev.contextUri == next.contextUri
        if (unchangedLocal) return
        holder.applyConnectPlayback(next)
        _snapshot.value = next
    }

    @Synchronized
    fun stopForOfflinePlayback() {
        invalidateSnapshot()
        localOwnershipExpiry?.cancel()
        localOwnershipExpiry = null
    }

    @Synchronized
    fun clear(keepLocalPlayback: Boolean = false) {
        invalidateSnapshot()
        localOwnershipExpiry?.cancel()
        localOwnershipExpiry = null
        val localGeneration = holder.captureLocalEvent()
        if (!keepLocalPlayback || localGeneration == null) {
            holder.connectUnavailable()
        }
        // Native playback owns local playback independently of Spotify Connect,
        // so dropping Connect or going offline must never expire local playback.
    }

    fun capture(action: String, value: Long? = null): ConnectCommand? = remoteCommand(snapshot.value, action, value)

    /** true means queued, not confirmed. Dealer state remains authoritative. No retries. */
    fun submit(command: ConnectCommand): Boolean {
        val current = snapshot.value ?: return false
        val validCommand = if (command.action == "play") {
            command.play != null && playbackLoadRoute(current, command.play) is PlaybackRoute.Remote
        } else remoteCommand(current, command.action, command.value, command.uri) != null
        if (current.target != command.target || !current.isRemote
            || sessions.current.value?.session != command.target.session
            || !validCommand) return false
        val requestEpoch = epoch.get()
        scope.launch {
            try {
                _error.value = null
                commandMutex.withLock {
                    withContext(Dispatchers.IO) {
                        check(requestEpoch == epoch.get() && sessions.current.value?.session == command.target.session) {
                            "Playback session changed before remote command"
                        }
                        check(client.sendConnectCommand(json.encodeToString(command))) { "Remote command rejected" }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A failure can follow delivery. Never retry Next or fall back to local Play.
                if (snapshot.value?.target == command.target) _error.value = error.message
            }
        }
        return true
    }
}
