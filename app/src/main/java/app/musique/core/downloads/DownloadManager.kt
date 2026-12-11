package app.musique.core.downloads

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import app.musique.core.AuthManager
import app.musique.core.AuthStateEvent
import app.musique.core.AuthStateEventBus
import app.musique.core.SpClient
import app.musique.core.spirc.SpircWrapper
import app.musique.data.metadata.Metadata
import app.musique.data.repository.LikedRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import app.musique.core.model.Episode
import app.musique.core.model.PlayableAudio
import app.musique.core.model.Track
import app.musique.core.model.toPlayableAudio
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.ConcurrentHashMap

/**
 * Spotify's Download feature: the playlists, albums, Liked Songs, Your Episodes and single episodes
 * switched to Download, the queue that fetches their songs one by one (respecting "Download using
 * cellular"), and the sync that follows songs added to or removed from them.
 *
 * A song in several downloaded collections is stored once and only deleted when no downloaded
 * collection holds it any more.
 */
@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: DownloadStore,
    val settings: DownloadSettings,
    private val spClient: SpClient,
    private val authManager: AuthManager,
    private val metadata: Metadata,
    private val spirc: SpircWrapper,
    private val likedRepository: LikedRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    @Volatile private var account: String? = null

    private val _collections = MutableStateFlow<List<DownloadCollection>>(emptyList())
    val collections: StateFlow<List<DownloadCollection>> = _collections.asStateFlow()

    /** Songs and episodes on disk, by uri. */
    private val _downloaded = MutableStateFlow<Set<String>>(emptySet())
    val downloaded: StateFlow<Set<String>> = _downloaded.asStateFlow()

    /** Items waiting, downloading or failed (downloaded ones are in [downloaded]). */
    private val _pending = MutableStateFlow<Map<String, ItemDownloadState>>(emptyMap())
    val pending: StateFlow<Map<String, ItemDownloadState>> = _pending.asStateFlow()

    private val _block = MutableStateFlow(DownloadBlock.NONE)
    val block: StateFlow<DownloadBlock> = _block.asStateFlow()

    private val _storageUsed = MutableStateFlow(0L)
    val storageUsed: StateFlow<Long> = _storageUsed.asStateFlow()

    private val network = MutableStateFlow(NetworkInfo(connected = false, unmetered = false))
    private val _offlineMode = MutableStateFlow(false)
    val offlineMode: StateFlow<Boolean> = _offlineMode.asStateFlow()
    private val kick = MutableStateFlow(0L)
    /** Uri -> when it failed, so a broken item is retried later instead of in a loop. */
    private val failedAt = ConcurrentHashMap<String, Long>()

    private data class NetworkInfo(val connected: Boolean, val unmetered: Boolean)

    private var started = false

    /** Called once the native library is initialised (OutifyApplication). */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        DownloadsNative.registerListener(object : DownloadsListener {
            override fun onProgress(uri: String, done: Long, total: Long) {
                _pending.update {
                    if (it[uri] is ItemDownloadState.Downloading) it + (uri to ItemDownloadState.Downloading(done, total))
                    else it
                }
            }

            override fun onOfflineEvent(type: String, uri: String, positionMs: Long) {
                OfflineEvents.emit(type, uri)
            }
        })
        // Offline right after launch: show the last account's downloads before any session.
        if (authManager.hasCachedCredentials()) store.lastAccount?.let { switchAccount(it) }
        else DownloadsNative.setAccount(null)
        watchNetwork()
        scope.launch { settings.offlineMode.collect { _offlineMode.value = it } }
        scope.launch {
            spirc.isUsableFlow.collect { usable ->
                if (!usable) return@collect
                val user = withContext(Dispatchers.IO) { runCatching { spClient.username() }.getOrNull() }
                if (!user.isNullOrBlank()) mutex.withLock {
                    if (authManager.hasCachedCredentials()) switchAccount(user)
                }
                syncAll()
                kickQueue()
            }
        }
        scope.launch {
            AuthStateEventBus.events.collect { event ->
                if (event == AuthStateEvent.PlaybackLoggedOut) mutex.withLock { switchAccount(null) }
            }
        }
        // Liked Songs changes reach the app through the collection listener; follow them.
        scope.launch {
            @OptIn(FlowPreview::class)
            likedRepository.observeCount().distinctUntilChanged().drop(1).debounce(5_000).collect {
                _collections.value.filter { it.kind == DownloadKind.LIKED_SONGS }.forEach { sync(it.uri) }
            }
        }
        // A periodic sync like Spotify's, for playlists edited elsewhere.
        scope.launch {
            while (true) {
                delay(SYNC_INTERVAL_MS)
                if (spirc.isUsable) syncAll()
            }
        }
        scope.launch { runQueue() }
        scope.launch {
            combine(network, settings.useCellular, offlineMode) { net, cellular, offline ->
                !offline && net.connected && (net.unmetered || cellular)
            }.distinctUntilChanged().collect { allowed ->
                if (!allowed) _pending.value.forEach { (uri, state) ->
                    if (state is ItemDownloadState.Downloading) DownloadsNative.cancel(uri)
                }
            }
        }
        DownloadIndicators.bind(this)
    }

    // ---- account ---------------------------------------------------------------------------

    private fun switchAccount(user: String?) {
        if (account == user) return
        _pending.value.keys.forEach { DownloadsNative.cancel(it) }
        DownloadsNative.setAccount(user)
        account = user
        _collections.value = user?.let(store::load).orEmpty()
        _pending.value = emptyMap()
        failedAt.clear()
        refreshDownloaded()
    }

    private fun refreshDownloaded() {
        val entries = runCatching {
            json.decodeFromString<List<DownloadEntry>>(DownloadsNative.list())
        }.getOrDefault(emptyList())
        _downloaded.value = entries.mapTo(HashSet()) { it.uri }
        _storageUsed.value = runCatching { DownloadsNative.storageUsed() }.getOrDefault(0L)
    }

    private fun persist() {
        account?.let { store.save(it, _collections.value) }
    }

    // ---- public API ------------------------------------------------------------------------

    /** The Download toggle's state for [uri]. */
    fun observeCollection(uri: String): Flow<CollectionDownloadState> =
        combine(_collections, _downloaded, _pending, _block) { collections, downloaded, pending, block ->
            val collection = collections.firstOrNull { it.uri == uri }
            val items = when {
                collection != null -> collection.wantedItems
                isDownloadable(uri) && collections.any { uri in it.items && uri !in it.excludedItems } -> listOf(uri)
                else -> return@combine CollectionDownloadState.NotDownloaded
            }
            if (items.isEmpty()) {
                return@combine if (collection != null && collection.syncedAt > 0) CollectionDownloadState.Failed(0, 0)
                else CollectionDownloadState.Downloading(0, 0, 0f, block)
            }
            val done = items.count { it in downloaded }
            val unavailable = items.count { it !in downloaded && pending[it] is ItemDownloadState.Failed }
            if (done == items.size) {
                CollectionDownloadState.Downloaded
            } else if (done + unavailable == items.size) {
                CollectionDownloadState.Failed(done, items.size)
            } else {
                val partial = items.sumOf { item ->
                    when {
                        item in downloaded -> 1.0
                        else -> ((pending[item] as? ItemDownloadState.Downloading)?.fraction ?: 0f).toDouble()
                    }
                }
                CollectionDownloadState.Downloading(done, items.size, (partial / items.size).toFloat(), block)
            }
        }.distinctUntilChanged()

    /**
     * Switches Download on for a collection. [items] may be null when the page does not hold the
     * full list (Liked Songs is windowed); it is then fetched from Spotify.
     */
    fun download(
        uri: String,
        kind: DownloadKind,
        name: String,
        subtitle: String? = null,
        imageUrl: String? = null,
        items: List<String>? = null,
    ) {
        scope.launch {
            mutex.withLock {
                if (account == null) return@launch
                val existing = _collections.value.firstOrNull { it.uri == uri }
                val collection = DownloadCollection(
                    uri = uri, kind = kind, name = name, subtitle = subtitle, imageUrl = imageUrl,
                    items = items?.filter(::isDownloadable) ?: existing?.items.orEmpty(),
                    addedAt = existing?.addedAt ?: System.currentTimeMillis(),
                    syncedAt = if (items != null) System.currentTimeMillis() else existing?.syncedAt ?: 0,
                )
                _collections.update { list -> list.filterNot { it.uri == uri } + collection }
                persist()
            }
            if (items == null) sync(uri)
            kickQueue()
        }
    }

    /** Switches Download off: deletes songs no other downloaded collection holds. */
    fun remove(uri: String) {
        scope.launch {
            mutex.withLock {
                _collections.update { list -> list.filterNot { it.uri == uri } }
                persist()
                removeOrphans()
            }
        }
    }

    fun removeItem(uri: String) {
        scope.launch {
            mutex.withLock {
                _collections.update { collections ->
                    collections.filterNot { it.uri == uri }.map { collection ->
                        if (uri in collection.items) collection.copy(excludedItems = collection.excludedItems + uri)
                        else collection
                    }
                }
                persist()
                removeOrphans()
            }
        }
    }

    /** Settings → Remove all downloads. */
    fun removeAll() {
        scope.launch {
            mutex.withLock {
                _collections.value = emptyList()
                persist()
                _pending.value = emptyMap()
                failedAt.clear()
                withContext(Dispatchers.IO) { runCatching { DownloadsNative.removeAll() } }
                refreshDownloaded()
            }
        }
    }

    fun retryFailed() {
        failedAt.clear()
        _pending.update { map -> map.filterValues { it !is ItemDownloadState.Failed } }
        kickQueue()
    }

    /** Fetches every downloaded collection's current songs and follows the changes. */
    fun syncAll() {
        scope.launch { _collections.value.map { it.uri }.forEach { sync(it) } }
    }

    /** Follows songs added to or removed from one downloaded collection (auto-sync). */
    suspend fun sync(uri: String) {
        if (!spirc.isUsable) return
        val collection = _collections.value.firstOrNull { it.uri == uri } ?: return
        val user = account
        val fresh = runCatching { fetchItems(collection) }
            .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "sync of $uri failed", it) }
            .getOrNull() ?: return
        mutex.withLock {
            if (user != account || _collections.value.none { it === collection }) return
            _collections.update { list ->
                list.map { if (it.uri == uri) it.copy(items = fresh.filter(::isDownloadable), syncedAt = System.currentTimeMillis()) else it }
            }
            persist()
            removeOrphans()
        }
        kickQueue()
    }

    /** Uses the page's own copy of a collection's songs when it is fresher than ours. */
    fun updateItems(uri: String, items: List<String>) {
        val current = _collections.value.firstOrNull { it.uri == uri } ?: return
        val filtered = items.filter(::isDownloadable)
        if (current.items == filtered) return
        scope.launch {
            mutex.withLock {
                if (_collections.value.none { it === current }) return@launch
                _collections.update { list -> list.map { if (it.uri == uri) it.copy(items = filtered, syncedAt = System.currentTimeMillis()) else it } }
                persist()
                removeOrphans()
            }
            kickQueue()
        }
    }

    private suspend fun fetchItems(collection: DownloadCollection): List<String> = withContext(Dispatchers.IO) {
        when (collection.kind) {
            DownloadKind.PLAYLIST -> metadata.getPlaylistMetadata(collection.uri, allowCached = false)
                ?.contents?.map { it.uri } ?: error("playlist unavailable")
            DownloadKind.ALBUM -> metadata.getAlbumMetadata(collection.uri)?.tracks ?: error("album unavailable")
            DownloadKind.LIKED_SONGS -> metadata.getLikedUris()
            DownloadKind.YOUR_EPISODES -> metadata.getSavedEpisodeUris()
            DownloadKind.EPISODE, DownloadKind.TRACK -> listOf(collection.uri)
            DownloadKind.SHOW -> metadata.getShowMetadata(collection.uri)?.episodes ?: error("show unavailable")
        }
    }

    private suspend fun removeOrphans() {
        val wanted = wantedItems()
        val orphans = _downloaded.value - wanted
        val pendingOrphans = _pending.value.keys - wanted
        if (pendingOrphans.isNotEmpty()) {
            pendingOrphans.forEach { runCatching { DownloadsNative.cancel(it) } }
            _pending.update { it - pendingOrphans }
        }
        if (orphans.isEmpty()) return
        withContext(Dispatchers.IO) {
            runCatching { DownloadsNative.remove(orphans.toTypedArray()) }.onFailure { Log.w(TAG, "cannot remove downloads", it) }
        }
        refreshDownloaded()
    }

    private fun wantedItems(): Set<String> = _collections.value.flatMapTo(LinkedHashSet()) { it.wantedItems }

    // ---- queue -----------------------------------------------------------------------------

    fun kickQueue() {
        kick.value = System.nanoTime()
    }

    private suspend fun runQueue() {
        combine(kick, network, settings.useCellular, spirc.isUsableFlow, offlineMode) { _, net, cellular, usable, offline ->
            Triple(net, cellular, usable && !offline)
        }.collect { (net, cellular, usable) ->
            val todo = nextItems()
            _pending.update { map ->
                map + todo.filter { it !in map }.associateWith { ItemDownloadState.Queued }
            }
            _block.value = when {
                todo.isEmpty() -> DownloadBlock.NONE
                !net.connected -> DownloadBlock.NO_NETWORK
                !net.unmetered && !cellular -> DownloadBlock.WAITING_FOR_WIFI
                !usable -> DownloadBlock.NO_NETWORK
                account == null -> DownloadBlock.NOT_SIGNED_IN
                else -> DownloadBlock.NONE
            }
            if (todo.isEmpty() || _block.value != DownloadBlock.NONE) {
                DownloadService.update(context, this@DownloadManager)
                return@collect
            }
            DownloadService.update(context, this@DownloadManager)
            // Drains the queue; a new kick (more items, network change) restarts the collect.
            for (uri in todo) {
                if (!stillAllowed()) break
                downloadOne(uri)
            }
            DownloadService.update(context, this@DownloadManager)
            // Items added while draining.
            if (nextItems().isNotEmpty() && stillAllowed()) kickQueue()
        }
    }

    private suspend fun stillAllowed(): Boolean {
        val net = network.value
        val cellular = settings.useCellular.first()
        return !offlineMode.value && net.connected && (net.unmetered || cellular) && spirc.isUsable
    }

    private fun nextItems(): List<String> {
        val now = System.currentTimeMillis()
        val downloaded = _downloaded.value
        return wantedItems().filter { uri ->
            uri !in downloaded && failedAt[uri]?.let { now - it > RETRY_FAILED_MS } != false
        }
    }

    private suspend fun downloadOne(uri: String) {
        val quality = settings.quality.first()
        val user = mutex.withLock {
            if (uri !in wantedItems() || account == null) return
            _pending.update { it + (uri to ItemDownloadState.Downloading(0, 0)) }
            account
        }
        val result = withContext(Dispatchers.IO) {
            runCatching { DownloadsNative.download(uri, quality.nativeIndex) }
        }
        val allowed = stillAllowed()
        mutex.withLock {
            if (user != account) return
            result.onSuccess {
                failedAt.remove(uri)
                _pending.update { it - uri }
                if (uri !in wantedItems()) {
                    withContext(Dispatchers.IO) { runCatching { DownloadsNative.remove(arrayOf(uri)) } }
                }
                refreshDownloaded()
            }.onFailure { error ->
                Log.w(TAG, "download of $uri failed", error)
                if (uri in wantedItems() && allowed) {
                    failedAt[uri] = System.currentTimeMillis()
                    _pending.update { it + (uri to ItemDownloadState.Failed(error.message ?: "failed")) }
                } else {
                    _pending.update { it - uri }
                }
            }
        }
    }

    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        fun evaluate(caps: NetworkCapabilities?) {
            network.value = NetworkInfo(
                connected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                unmetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true ||
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true,
            )
        }
        val initialNetwork = cm.activeNetwork
        evaluate(cm.getNetworkCapabilities(initialNetwork))
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var current = initialNetwork

                override fun onAvailable(network: Network) {
                    current = network
                }

                override fun onLost(network: Network) {
                    if (network != current) return
                    current = null
                    evaluate(null)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (network == current) evaluate(caps)
                }
            })
        }.onFailure { Log.w(TAG, "cannot watch the network", it) }
    }

    /** Whether the phone has a usable connection (for the offline UI). */
    val isOnline: Flow<Boolean> = combine(network, offlineMode) { net, offline ->
        net.connected && !offline
    }.distinctUntilChanged()
    val hasConnection: Boolean get() = network.value.connected

    /** Downloaded collections whose items are all on disk or at least partly so. */
    fun downloadedItemsOf(uri: String): List<String> {
        return itemsOf(uri).filter { it in _downloaded.value }
    }

    internal fun itemsOf(uri: String): List<String> =
        _collections.value.firstOrNull { it.uri == uri }?.wantedItems.orEmpty()

    suspend fun savedAudio(uris: List<String>): Map<String, PlayableAudio> = withContext(Dispatchers.IO) {
        uris.distinct().chunked(100).flatMap { batch ->
            val items = runCatching {
                json.decodeFromString<JsonArray>(DownloadsNative.savedMetadata(batch.toTypedArray()))
            }.getOrElse { JsonArray(emptyList()) }
            items.mapNotNull { item ->
                runCatching {
                    val uri = item.jsonObject.getValue("uri").jsonPrimitive.content
                    val audio = if (uri.startsWith("spotify:episode:")) {
                        json.decodeFromJsonElement<Episode>(item).toPlayableAudio()
                    } else {
                        json.decodeFromJsonElement<Track>(item).toPlayableAudio()
                    }
                    uri to audio
                }.getOrNull()
            }
        }.toMap()
    }

    companion object {
        private const val TAG = "Downloads"
        private const val SYNC_INTERVAL_MS = 30 * 60 * 1000L
        private const val RETRY_FAILED_MS = 10 * 60 * 1000L

        fun isDownloadable(uri: String): Boolean =
            uri.startsWith("spotify:track:") || uri.startsWith("spotify:episode:")
    }
}
