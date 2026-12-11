package app.musique.ui.viewmodel.library

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.BlendInvitation
import app.musique.core.BlendMember
import app.musique.core.SpotifyLinkResolver
import app.musique.core.library.LibraryClient
import app.musique.core.library.LibraryKind
import app.musique.data.metadata.Metadata
import app.musique.data.repository.PlaylistLibraryChanges
import app.musique.data.repository.SocialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

/** A Blend in your library with its members, for the Blends page. */
data class BlendSummary(
    val uri: String,
    val name: String,
    val coverUrl: String?,
    val members: List<BlendMember>,
    val tasteMatch: Int? = null,
)

sealed interface InvitationState {
    data object None : InvitationState
    data object Loading : InvitationState
    data class Ready(val invitation: BlendInvitation) : InvitationState
    data class Error(val message: String?) : InvitationState
}

enum class PendingInvitePhase { Pending, Joined, Expired, Full }

data class PendingInviteUiState(
    val link: String,
    val invitationId: String?,
    val phase: PendingInvitePhase = PendingInvitePhase.Pending,
    val playlistUri: String? = null,
    val members: List<BlendMember> = emptyList(),
    val checking: Boolean = false,
    val createdAtMs: Long = 0L,
)

internal const val PENDING_INVITE_TTL_MS = 24L * 60L * 60L * 1000L

internal fun isPendingInviteExpired(createdAtMs: Long, nowMs: Long): Boolean =
    createdAtMs > 0L && nowMs - createdAtMs >= PENDING_INVITE_TTL_MS

internal fun resolvePendingInvitePhase(
    pageType: String,
    playlistUri: String?,
    createdAtMs: Long,
    nowMs: Long,
): PendingInvitePhase = when {
    pageType == BlendInvitation.ALREADY_JOINED && !playlistUri.isNullOrBlank() -> PendingInvitePhase.Joined
    pageType == BlendInvitation.DELETED -> PendingInvitePhase.Expired
    pageType == BlendInvitation.MAX_MEMBERS -> PendingInvitePhase.Full
    isPendingInviteExpired(createdAtMs, nowMs) -> PendingInvitePhase.Expired
    else -> PendingInvitePhase.Pending
}

internal fun shouldAutoOpenPendingBlend(
    phase: PendingInvitePhase,
    playlistUri: String?,
    autoOpenOnJoin: Boolean,
    isForeground: Boolean,
    alreadyOpened: Boolean,
): Boolean = phase == PendingInvitePhase.Joined &&
    !playlistUri.isNullOrBlank() &&
    autoOpenOnJoin &&
    isForeground &&
    !alreadyOpened

@Serializable
internal data class StoredPendingBlendInvite(
    val link: String,
    val invitationId: String? = null,
    val playlistUri: String? = null,
    val phase: String = PendingInvitePhase.Pending.name,
    val opened: Boolean = false,
    val createdAtMs: Long = 0L,
)

internal const val DEFAULT_BLEND_POLL_INTERVAL_MS = 5_000L

internal class BlendSessionController(
    private val scope: CoroutineScope,
    private val fetchInvitation: suspend (String) -> BlendInvitation,
    private val createInviteLink: suspend () -> String,
    private val resolveInviteId: suspend (String) -> String?,
    private val joinBlendInvite: suspend (String) -> String,
    private val onBlendAvailable: suspend (String) -> Unit,
    private val loadStoredInvite: () -> StoredPendingBlendInvite?,
    private val saveStoredInvite: (StoredPendingBlendInvite?) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val pollIntervalMs: Long = DEFAULT_BLEND_POLL_INTERVAL_MS,
) {
    private val _invitation = MutableStateFlow<InvitationState>(InvitationState.None)
    val invitation: StateFlow<InvitationState> = _invitation.asStateFlow()

    private val _pendingInvite = MutableStateFlow<PendingInviteUiState?>(null)
    val pendingInvite: StateFlow<PendingInviteUiState?> = _pendingInvite.asStateFlow()

    private val _activeInviteSheetLink = MutableStateFlow<String?>(null)
    val activeInviteSheetLink: StateFlow<String?> = _activeInviteSheetLink.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _events = MutableSharedFlow<BlendViewModel.Event>(extraBufferCapacity = 4)
    val events: SharedFlow<BlendViewModel.Event> = _events

    private var invitationId: String? = null
    private var pollJob: Job? = null
    private val pendingInviteMutex = Mutex()
    private val incomingInviteMutex = Mutex()

    @Volatile
    private var isForeground: Boolean = false

    @Volatile
    private var openedIncomingInviteId: String? = null

    init {
        restorePendingInvite()
    }

    fun setForeground(foreground: Boolean) {
        if (isForeground == foreground) return
        isForeground = foreground
        if (foreground) {
            ensurePolling()
        } else {
            pollJob?.cancel()
            pollJob = null
        }
    }

    fun load(invitationId: String?) {
        if (invitationId != null && invitationId != this.invitationId) {
            this.invitationId = invitationId
            openedIncomingInviteId = null
            launchLoadInvitation(invitationId)
        } else if (invitationId == null && this.invitationId != null) {
            this.invitationId = null
            openedIncomingInviteId = null
            _invitation.value = InvitationState.None
        }
        refreshPendingInvite(autoOpenOnJoin = false)
        ensurePolling()
    }

    fun refreshOnResume() {
        val currentId = invitationId
        val invState = (_invitation.value as? InvitationState.Ready)?.invitation
        if (currentId != null && invState?.pageType == BlendInvitation.PENDING_INVITATION) {
            launchLoadInvitation(currentId, silent = true)
        }
        refreshPendingInvite(autoOpenOnJoin = true)
        ensurePolling()
    }

    fun refreshInvitationStatus() {
        val currentId = invitationId ?: return
        launchLoadInvitation(currentId, silent = false)
    }

    private fun launchLoadInvitation(
        id: String,
        silent: Boolean = false,
        autoOpenIfJoined: Boolean = true,
    ) {
        scope.launch {
            fetchAndApplyInvitation(id, silent = silent, autoOpenIfJoined = autoOpenIfJoined)
        }
    }

    private suspend fun fetchAndApplyInvitation(
        id: String,
        silent: Boolean = false,
        autoOpenIfJoined: Boolean = true,
    ): Boolean = incomingInviteMutex.withLock {
        if (this.invitationId != id) return@withLock false
        if (!silent) _invitation.value = InvitationState.Loading
        val result = runSuspendCatching { fetchInvitation(id) }
        if (this.invitationId != id) return@withLock false
        result
            .onSuccess { invitation ->
                _invitation.value = InvitationState.Ready(invitation)
                val uri = invitation.playlistUri?.takeIf { it.isNotBlank() }
                if (invitation.pageType == BlendInvitation.ALREADY_JOINED && uri != null) {
                    onBlendAvailable(uri)
                    if (autoOpenIfJoined && isForeground && openedIncomingInviteId != id) {
                        openedIncomingInviteId = id
                        _events.tryEmit(BlendViewModel.Event.OpenBlend(uri))
                    }
                    return@withLock false
                }
                return@withLock invitation.pageType == BlendInvitation.PENDING_INVITATION
            }
            .onFailure {
                if (!silent) _invitation.value = InvitationState.Error(it.message)
            }
        return@withLock (_invitation.value as? InvitationState.Ready)?.invitation?.pageType ==
            BlendInvitation.PENDING_INVITATION
    }

    suspend fun createInviteAndAwait(): Result<String> {
        if (_busy.value) return Result.failure(IllegalStateException("Busy"))
        _busy.value = true
        return try {
            val result = runSuspendCatching {
                val link = createInviteLink()
                val inviteId = resolveInviteId(link)
                link to inviteId
            }
            result.onSuccess { (link, inviteId) ->
                val createdAtMs = nowMs()
                val stored = StoredPendingBlendInvite(
                    link = link,
                    invitationId = inviteId,
                    phase = PendingInvitePhase.Pending.name,
                    opened = false,
                    createdAtMs = createdAtMs,
                )
                saveStoredInvite(stored)
                _pendingInvite.value = PendingInviteUiState(
                    link = link,
                    invitationId = inviteId,
                    phase = PendingInvitePhase.Pending,
                    createdAtMs = createdAtMs,
                )
                _activeInviteSheetLink.value = link
                ensurePolling()
            }.onFailure {
                _events.tryEmit(BlendViewModel.Event.Failed(it.message))
            }
            result.map { it.first }
        } finally {
            _busy.value = false
        }
    }

    fun createInvite() {
        if (_busy.value) return
        scope.launch {
            createInviteAndAwait()
        }
    }

    fun dismissInviteSheet() {
        _activeInviteSheetLink.value = null
    }

    fun showInviteSheetForPending() {
        _pendingInvite.value?.link?.let { _activeInviteSheetLink.value = it }
    }

    fun dismissPendingInvite() {
        saveStoredInvite(null)
        _pendingInvite.value = null
        pollJob?.cancel()
        pollJob = null
    }

    fun refreshPendingInvite(autoOpenOnJoin: Boolean = true) {
        scope.launch {
            checkPendingInviteOnce(autoOpenOnJoin)
        }
    }

    suspend fun checkPendingInviteOnce(autoOpenOnJoin: Boolean): Boolean = pendingInviteMutex.withLock {
        val current = _pendingInvite.value ?: return@withLock false
        val inviteId = current.invitationId ?: return@withLock false
        if (current.phase == PendingInvitePhase.Expired || current.phase == PendingInvitePhase.Full) {
            return@withLock false
        }
        val currentNow = nowMs()
        if (isPendingInviteExpired(current.createdAtMs, currentNow)) {
            markPendingInviteExpiredLocked(current)
            return@withLock false
        }
        _pendingInvite.value = current.copy(checking = true)
        val result = runSuspendCatching { fetchInvitation(inviteId) }
        val fresh = _pendingInvite.value
        if (fresh == null || fresh.invitationId != inviteId) {
            return@withLock false
        }
        return@withLock result.fold(
            onSuccess = { invitation ->
                applyPendingInvitationUpdateLocked(fresh, inviteId, invitation, autoOpenOnJoin)
            },
            onFailure = {
                val nowAfter = nowMs()
                if (fresh.phase == PendingInvitePhase.Pending && isPendingInviteExpired(fresh.createdAtMs, nowAfter)) {
                    markPendingInviteExpiredLocked(fresh)
                    false
                } else {
                    _pendingInvite.value = fresh.copy(checking = false)
                    fresh.phase == PendingInvitePhase.Pending
                }
            },
        )
    }

    private fun markPendingInviteExpiredLocked(current: PendingInviteUiState) {
        val expired = current.copy(phase = PendingInvitePhase.Expired, checking = false)
        _pendingInvite.value = expired
        val previous = loadStoredInvite()?.takeIf { it.invitationId == current.invitationId }
        saveStoredInvite(
            StoredPendingBlendInvite(
                link = current.link,
                invitationId = current.invitationId,
                playlistUri = current.playlistUri,
                phase = PendingInvitePhase.Expired.name,
                opened = previous?.opened == true,
                createdAtMs = current.createdAtMs.takeIf { it > 0L } ?: previous?.createdAtMs ?: 0L,
            )
        )
    }

    private suspend fun applyPendingInvitationUpdateLocked(
        fresh: PendingInviteUiState,
        inviteId: String,
        invitation: BlendInvitation,
        autoOpenOnJoin: Boolean,
    ): Boolean {
        val currentNow = nowMs()
        val effectiveCreatedAt = fresh.createdAtMs.takeIf { it > 0L } ?: currentNow
        val members = invitation.members.map { BlendMember(it.username, it.name.ifBlank { null }, it.imageUrl) }
        val playlistUri = invitation.playlistUri?.takeIf { it.isNotBlank() }
        val phase = resolvePendingInvitePhase(invitation.pageType, playlistUri, effectiveCreatedAt, currentNow)
        val previous = loadStoredInvite()?.takeIf { it.invitationId == inviteId }
        val alreadyOpened = previous?.opened == true
        val autoOpenNow = shouldAutoOpenPendingBlend(
            phase = phase,
            playlistUri = playlistUri,
            autoOpenOnJoin = autoOpenOnJoin,
            isForeground = isForeground,
            alreadyOpened = alreadyOpened,
        )
        val updatedState = fresh.copy(
            phase = phase,
            playlistUri = playlistUri,
            members = members,
            checking = false,
            createdAtMs = effectiveCreatedAt,
        )
        _pendingInvite.value = updatedState
        saveStoredInvite(
            StoredPendingBlendInvite(
                link = fresh.link,
                invitationId = inviteId,
                playlistUri = playlistUri,
                phase = phase.name,
                opened = alreadyOpened || autoOpenNow,
                createdAtMs = previous?.createdAtMs?.takeIf { it > 0L } ?: effectiveCreatedAt,
            )
        )
        if (phase == PendingInvitePhase.Joined && playlistUri != null) {
            onBlendAvailable(playlistUri)
            if (autoOpenNow) {
                _activeInviteSheetLink.value = null
                _events.tryEmit(BlendViewModel.Event.OpenBlend(playlistUri))
            }
        }
        return phase == PendingInvitePhase.Pending
    }

    suspend fun joinAndAwait() {
        val id = invitationId ?: return
        if (_busy.value) return
        _busy.value = true
        try {
            runSuspendCatching { joinBlendInvite(id) }
                .onSuccess { uri ->
                    onBlendAvailable(uri)
                    openedIncomingInviteId = id
                    fetchAndApplyInvitation(id, silent = true, autoOpenIfJoined = false)
                    _events.tryEmit(BlendViewModel.Event.OpenBlend(uri))
                }
                .onFailure { _events.tryEmit(BlendViewModel.Event.Failed(it.message)) }
        } finally {
            _busy.value = false
        }
    }

    fun join() {
        if (invitationId == null || _busy.value) return
        scope.launch {
            joinAndAwait()
        }
    }

    fun ensurePolling() {
        pollJob?.cancel()
        if (!isForeground) {
            pollJob = null
            return
        }
        pollJob = scope.launch {
            while (isActive && isForeground) {
                val now = nowMs()
                val pending = _pendingInvite.value
                val expiredNow = pending != null &&
                    pending.phase == PendingInvitePhase.Pending &&
                    isPendingInviteExpired(pending.createdAtMs, now)
                if (pending != null && expiredNow) {
                    pendingInviteMutex.withLock {
                        val current = _pendingInvite.value
                        if (current != null &&
                            current.invitationId == pending.invitationId &&
                            current.phase == PendingInvitePhase.Pending &&
                            isPendingInviteExpired(current.createdAtMs, nowMs())
                        ) {
                            markPendingInviteExpiredLocked(current)
                        }
                    }
                }
                val freshPending = _pendingInvite.value
                val shouldPollPending = freshPending != null &&
                    freshPending.invitationId != null &&
                    freshPending.phase == PendingInvitePhase.Pending &&
                    !isPendingInviteExpired(freshPending.createdAtMs, now)
                val inv = (_invitation.value as? InvitationState.Ready)?.invitation
                val incomingId = invitationId?.takeIf {
                    inv?.pageType == BlendInvitation.PENDING_INVITATION
                }
                if (!shouldPollPending && incomingId == null) break
                delay(pollIntervalMs)
                if (!isActive || !isForeground) break
                if (shouldPollPending && _pendingInvite.value?.phase == PendingInvitePhase.Pending) {
                    checkPendingInviteOnce(autoOpenOnJoin = true)
                }
                if (incomingId != null) {
                    fetchAndApplyInvitation(incomingId, silent = true, autoOpenIfJoined = true)
                }
            }
        }
    }

    private fun restorePendingInvite() {
        val stored = loadStoredInvite() ?: return
        val now = nowMs()
        val effectiveCreatedAt = stored.createdAtMs.takeIf { it > 0L } ?: now
        var phase = runCatching { PendingInvitePhase.valueOf(stored.phase) }
            .getOrDefault(PendingInvitePhase.Pending)
        if (phase == PendingInvitePhase.Pending && isPendingInviteExpired(effectiveCreatedAt, now)) {
            phase = PendingInvitePhase.Expired
        }
        if (effectiveCreatedAt != stored.createdAtMs || phase.name != stored.phase) {
            saveStoredInvite(stored.copy(createdAtMs = effectiveCreatedAt, phase = phase.name))
        }
        _pendingInvite.value = PendingInviteUiState(
            link = stored.link,
            invitationId = stored.invitationId,
            phase = phase,
            playlistUri = stored.playlistUri,
            createdAtMs = effectiveCreatedAt,
        )
    }

    fun clear() {
        pollJob?.cancel()
        pollJob = null
    }
}

private inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        Result.failure(err)
    }

/**
 * The Blend page: create (invite link + copy/share sheet), live pending/joined invite state,
 * join from an invite link, and the Blends in your library.
 */
@HiltViewModel
class BlendViewModel @Inject constructor(
    private val social: SocialRepository,
    private val metadata: Metadata,
    private val libraryClient: LibraryClient,
    private val json: Json,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _blends = MutableStateFlow<List<BlendSummary>?>(null)
    val blends: StateFlow<List<BlendSummary>?> = _blends

    sealed interface Event {
        data class OpenBlend(val playlistUri: String) : Event
        data class Failed(val reason: String?) : Event
    }

    private val controller = BlendSessionController(
        scope = viewModelScope,
        fetchInvitation = { id -> social.blendInvitation(id) },
        createInviteLink = { social.blendInvite() },
        resolveInviteId = { link ->
            withContext(Dispatchers.IO) {
                SpotifyLinkResolver.blendInvitationId(link)
                    ?: SpotifyLinkResolver.resolve(link)?.let { SpotifyLinkResolver.blendInvitationId(it) }
            }
        },
        joinBlendInvite = { id -> social.joinBlend(id) },
        onBlendAvailable = { uri ->
            metadata.addLikedPlaylist(uri)
            PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(uri))
            loadBlends()
        },
        loadStoredInvite = ::loadStoredInvite,
        saveStoredInvite = ::saveStoredInvite,
    )

    val invitation: StateFlow<InvitationState> = controller.invitation
    val pendingInvite: StateFlow<PendingInviteUiState?> = controller.pendingInvite
    val activeInviteSheetLink: StateFlow<String?> = controller.activeInviteSheetLink
    val busy: StateFlow<Boolean> = controller.busy
    val events: SharedFlow<Event> = controller.events

    fun setForeground(foreground: Boolean) = controller.setForeground(foreground)

    fun load(invitationId: String?) {
        controller.load(invitationId)
        if (_blends.value == null) loadBlends()
    }

    fun refreshOnResume() = controller.refreshOnResume()

    fun refreshInvitationStatus() = controller.refreshInvitationStatus()

    fun loadBlends() {
        viewModelScope.launch {
            runSuspendCatching {
                val fromLibrary = runSuspendCatching {
                    libraryClient.page(listOf("Playlists"), null, "", null, 0, 200).items
                }.getOrElse {
                    libraryClient.cached(listOf("Playlists"), null, null)?.items.orEmpty()
                }.filter {
                    it.kind == LibraryKind.Playlist &&
                        (it.ownerUsername.equals("spotify", ignoreCase = true) ||
                            it.ownerUri.equals("spotify:user:spotify", ignoreCase = true))
                }

                val candidateByUri = linkedMapOf<String, Pair<String, String?>>()
                fromLibrary.forEach { entry ->
                    candidateByUri[entry.uri] = entry.name to entry.imageUrl
                }

                // Also inspect locally tracked liked playlists (covers freshly joined Blends before libraryV3 reflects them).
                val likedUris = metadata.observeLikedPlaylistUris().first()
                val missingLiked = likedUris.filterNot { it in candidateByUri }
                if (missingLiked.isNotEmpty()) {
                    metadata.observePlaylists(missingLiked).first()
                        .filter { it.ownerUsername.equals("spotify", ignoreCase = true) }
                        .forEach { playlist ->
                            val cover = playlist.attributes.pictureId.takeIf { it.isNotBlank() }
                                ?.let { "https://i.scdn.co/image/$it" }
                            candidateByUri[playlist.uri] = playlist.attributes.name to cover
                        }
                }

                val gate = Semaphore(4)
                candidateByUri.entries.map { (uri, meta) ->
                    async {
                        gate.withPermit {
                            runSuspendCatching { social.playlistFormat(uri.substringAfterLast(':')) }.getOrNull()
                                ?.takeIf { it.isBlend }
                                ?.let { info ->
                                    BlendSummary(
                                        uri = uri,
                                        name = info.name.ifBlank { meta.first },
                                        coverUrl = meta.second,
                                        members = info.members,
                                        tasteMatch = info.tasteMatch,
                                    )
                                }
                        }
                    }
                }.awaitAll().filterNotNull()
            }.onSuccess { _blends.value = it }
                .onFailure {
                    Log.w(TAG, "blends unavailable", it)
                    _blends.value = emptyList()
                }
        }
    }

    fun createInvite() = controller.createInvite()

    fun dismissInviteSheet() = controller.dismissInviteSheet()

    fun showInviteSheetForPending() = controller.showInviteSheetForPending()

    fun dismissPendingInvite() = controller.dismissPendingInvite()

    fun refreshPendingInvite(autoOpenOnJoin: Boolean = true) =
        controller.refreshPendingInvite(autoOpenOnJoin)

    fun join() = controller.join()

    suspend fun resolveInvitationIdFromLink(rawLink: String): String? = withContext(Dispatchers.IO) {
        val trimmed = rawLink.trim()
        if (trimmed.isEmpty()) return@withContext null
        SpotifyLinkResolver.blendInvitationId(trimmed)
            ?: if (trimmed.contains("spotify.link", ignoreCase = true)) {
                SpotifyLinkResolver.resolve(trimmed)?.let { SpotifyLinkResolver.blendInvitationId(it) }
            } else null
    }

    private fun loadStoredInvite(): StoredPendingBlendInvite? {
        val raw = prefs.getString(KEY_PENDING_INVITE, null) ?: return null
        return runCatching { json.decodeFromString<StoredPendingBlendInvite>(raw) }.getOrNull()
    }

    private fun saveStoredInvite(invite: StoredPendingBlendInvite?) {
        prefs.edit().apply {
            if (invite == null) remove(KEY_PENDING_INVITE)
            else putString(KEY_PENDING_INVITE, json.encodeToString(invite))
        }.apply()
    }

    override fun onCleared() {
        super.onCleared()
        controller.clear()
    }

    private companion object {
        const val TAG = "BlendViewModel"
        const val PREFS_NAME = "musique_blend_prefs"
        const val KEY_PENDING_INVITE = "pending_invite"
    }
}
