package com.fuzzymistborn.jellyjar.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fuzzymistborn.jellyjar.api.ItemsResponse
import com.fuzzymistborn.jellyjar.api.JellyfinImageHelper
import com.fuzzymistborn.jellyjar.data.local.DownloadEntity
import com.fuzzymistborn.jellyjar.data.local.FavoriteEntity
import com.fuzzymistborn.jellyjar.data.local.playbackUri
import com.fuzzymistborn.jellyjar.data.repository.*
import com.fuzzymistborn.jellyjar.model.*
import com.fuzzymistborn.jellyjar.model.SortOrder
import com.fuzzymistborn.jellyjar.util.NetworkMonitor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

// ─── Library ViewModel ────────────────────────────────────────────────────────

data class LibraryState(
    val items: List<JellyfinItem> = emptyList(),
    val libraries: List<JellyfinLibrary> = emptyList(),
    val selectedLibrary: String? = null,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isRefreshing: Boolean = false,
    val totalCount: Int = 0,
    val isOnline: Boolean = true,
    val jellyfinAvailable: Boolean = true,
    // Jellyfin rejected the saved token (see NetworkMonitor.authExpired).
    val authExpired: Boolean = false,
    // First run: no Jellyfin sign-in saved yet. Home shows setup guidance instead of an
    // "unreachable" banner. False until settings first load, so a signed-in start doesn't flash it.
    val needsSetup: Boolean = false,
    // A retry the user can see is in flight (Retry button, reconnect, app returning to front).
    val isReconnecting: Boolean = false,
    val featuredItem: JellyfinItem? = null,
    val jellyfinUrl: String = "",
    val jellyfinToken: String = "",
    val downloadStatuses: Map<String, String> = emptyMap(),
    val downloadProgress: Map<String, Float> = emptyMap(),
    val searchQuery: String = "",
    val sortOrder: SortOrder = SortOrder.DEFAULT,
    // `items` came from the server with searchQuery/sortOrder already applied (see
    // LibraryViewModel.fetchPage). Offline grids hold every item and are filtered here instead.
    val serverFiltered: Boolean = false,
    val genres: List<String> = emptyList(),
    val selectedGenre: String? = null,
    val showContinueWatching: Boolean = true,
    val showRecentlyAdded: Boolean = true,
    val showMyList: Boolean = true,
    val genreFilterEnabled: Boolean = true,
    val kidModeEnabled: Boolean = false,
    val globalSearchActive: Boolean = false,
    val globalSearchQuery: String = "",
    val globalSearchResults: List<JellyfinItem> = emptyList(),
    val isGlobalSearching: Boolean = false,
    val resumeItems: List<JellyfinItem> = emptyList(),
    val recentlyAdded: List<JellyfinItem> = emptyList(),
    val favoriteIds: Set<String> = emptySet(),
    val favoriteItems: List<JellyfinItem> = emptyList(),
    // Up to 4 thumbnails from completed downloads, shown as a mosaic on the home grid's
    // Downloads tile so it reads as artwork-first like every other tile, not a flat icon card.
    val downloadThumbnails: List<String> = emptyList(),
    // Local artwork for the offline-only synthetic library tiles (library id → file:// URI). The
    // server has no image under those ids, so without this the tiles render as plain black.
    val offlineLibraryArt: Map<String, String> = emptyMap(),
) {
    val hasMore: Boolean get() = items.size < totalCount

    val displayItems: List<JellyfinItem> get() {
        if (serverFiltered) return items
        var result = items
        if (searchQuery.isNotBlank()) {
            result = result.filter { it.name.contains(searchQuery, ignoreCase = true) }
        }
        result = when (sortOrder) {
            SortOrder.DEFAULT -> result
            SortOrder.ALPHABETICAL -> result.sortedBy { it.name.lowercase() }
            SortOrder.YEAR_ASC -> result.sortedBy { it.year ?: 0 }
            SortOrder.YEAR_DESC -> result.sortedByDescending { it.year ?: 0 }
            SortOrder.RATING_DESC -> result.sortedByDescending { it.communityRating ?: 0f }
            // Filters out watched items entirely rather than just sorting them last — the chip
            // is labeled "Unwatched", which reads as a filter, not a sort.
            SortOrder.UNWATCHED_FIRST -> result.filter { it.userData?.played != true }
        }
        return result
    }
}

// Backoff while the server is unreachable; the last entry repeats.
private val RETRY_DELAYS_MS = listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val jellyfinRepo: JellyfinRepository,
    private val downloadRepo: DownloadRepository,
    private val settings: SettingsRepository,
    private val networkMonitor: NetworkMonitor,
    private val favoriteRepo: com.fuzzymistborn.jellyjar.data.repository.FavoriteRepository,
    private val playbackSync: com.fuzzymistborn.jellyjar.data.repository.PlaybackSyncRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(LibraryState())
    val state: StateFlow<LibraryState> = _state.asStateFlow()

    // loadLibrary() fires from seven places (network-state and offline-libraries collectors,
    // refresh, selectLibrary, setSortOrder). Two overlapping loads race to write `items`, and the
    // slower one wins — leaving the grid showing the library you just switched away from.
    private var libraryJob: Job? = null
    // A page still loading when search/sort/genre change would be appended to the new results.
    private var loadMoreJob: Job? = null
    private var searchJob: Job? = null

    // Whether `libraries` currently holds the server's list rather than the offline stand-ins.
    // serverReachable can flip back to true from another screen (Detail loading an item), which
    // stops the retry loop — without this the home screen stayed on the downloads-only tiles,
    // with no banner, until the next reconnect.
    private var librariesLoadedOnline = false

    // Bumped by retryConnection() so the backoff loop restarts from its shortest delay.
    private val retryGeneration = MutableStateFlow(0)

    init {
        // Handles the very first time we observe `online == true` (app start); every later
        // false->true transition is handled once by `reconnected` below — collecting both here and
        // there would fire loadLibrary() twice for the same reconnect. The flag is only set once we
        // actually act on an online reading, NOT on the first emission: isOnline is a StateFlow
        // seeded false (see NetworkMonitor), so the first emission is always that false seed. Keying
        // off "first emission" would burn the flag on that seed and leave the real online cold-start
        // load to depend entirely on the `reconnected` edge — a replay=0 race that can drop the load.
        var initialLoadDone = false
        viewModelScope.launch {
            networkMonitor.isOnline.collect { online ->
                _state.update { it.copy(isOnline = online) }
                if (online && !initialLoadDone) {
                    initialLoadDone = true
                    loadLibrary()
                }
            }
        }
        // Keeps the offline synthetic library tiles (Movies/TV Shows, filtered to what's actually
        // downloaded) continuously in sync with connectivity and the download set, rather than
        // computing them once at the instant connectivity is lost. A one-shot computation at that
        // single edge can miss the case where the app is already offline at cold start and this
        // collector's first reading races the "online" one above, or where downloads change while
        // already offline — recomputing on every relevant change avoids that class of bug entirely.
        // Mirrors the shared cross-screen signal into local state so a live-call failure
        // discovered on another screen (Detail, Player) flips this screen's offline view too,
        // without waiting for this ViewModel's own next Jellyfin call to fail.
        viewModelScope.launch {
            networkMonitor.serverReachable.collect { reachable ->
                _state.update { it.copy(jellyfinAvailable = reachable) }
            }
        }
        viewModelScope.launch {
            networkMonitor.authExpired.collect { expired ->
                _state.update { it.copy(authExpired = expired) }
            }
        }
        // The home rows are only fetched by loadLibrary(), and this ViewModel outlives a trip to
        // the player, so Continue Watching stayed stale until a pull-to-refresh or relaunch.
        viewModelScope.launch {
            playbackSync.reported.collect {
                if (_state.value.jellyfinAvailable && libraryJob?.isActive != true) loadHomeRows()
            }
        }
        viewModelScope.launch {
            combine(
                networkMonitor.isOnline,
                _state.map { it.jellyfinAvailable }.distinctUntilChanged(),
                downloadRepo.completedDownloads,
            ) { online, jellyfinAvailable, downloads -> Triple(online, jellyfinAvailable, downloads) }
                .collect { (online, jellyfinAvailable, downloads) ->
                    if (!online || !jellyfinAvailable) {
                        librariesLoadedOnline = false
                        _state.update { s ->
                            s.copy(
                                libraries = syntheticLibrariesFor(downloads),
                                resumeItems = emptyList(),
                                recentlyAdded = emptyList(),
                            )
                        }
                    } else if (!librariesLoadedOnline &&
                        !_state.value.authExpired && libraryJob?.isActive != true
                    ) {
                        // Online and reachable but still on the offline stand-ins. The edge-driven
                        // reloads (reconnected, serverReachable false->true) each depend on seeing
                        // the other signal at the right instant — an outage that begins and ends
                        // while the player is on top could miss both and strand the home screen
                        // with no banner and no retry. This level check can't be missed.
                        loadLibrary(isRefresh = true)
                    }
                }
        }
        // Retry Jellyfin with backoff when online but the server is unreachable; stops once
        // available. Starts short: right after Wi-Fi rejoins, the first attempt often fails while
        // DHCP/routing settle, and a 15s first retry left the home screen offline long after the
        // server was back. Not run for a rejected token — retrying the same token can't fix it.
        var wasAvailable = true
        viewModelScope.launch {
            combine(
                _state.map { it.jellyfinAvailable }.distinctUntilChanged(),
                _state.map { it.authExpired }.distinctUntilChanged(),
                retryGeneration,
            ) { available, expired, _ -> available to expired }
                .collectLatest { (available, expired) ->
                    val becameAvailable = available && !wasAvailable
                    wasAvailable = available
                    if (available) {
                        // Reachable again, but found by another screen: our libraries are still
                        // the offline stand-ins, so fetch the real ones. Only on the edge — the
                        // cold-start load belongs to the isOnline collector above.
                        if (becameAvailable && !librariesLoadedOnline &&
                            networkMonitor.isOnline.value
                        ) {
                            loadLibrary(isRefresh = true)
                        }
                        return@collectLatest
                    }
                    if (expired) return@collectLatest
                    for (delayMs in RETRY_DELAYS_MS.asSequence() + generateSequence { RETRY_DELAYS_MS.last() }) {
                        kotlinx.coroutines.delay(delayMs)
                        if (_state.value.isOnline) {
                            loadLibrary(isRefresh = true)
                        }
                    }
                }
        }
        // Device connectivity dropped and came back (Wi-Fi toggle, network switch, etc.) —
        // re-check Jellyfin immediately instead of waiting on the backoff loop above, mirroring
        // DetailViewModel's use of the same signal. The first `reconnected` emission is always the
        // cold-start seed(false)->true resolution (NetworkMonitor seeds isOnline false), which the
        // isOnline collector above already handles as the initial load — skip it here so the two
        // don't both fire loadLibrary() for that one edge.
        var firstReconnect = true
        viewModelScope.launch {
            networkMonitor.reconnected.collect {
                if (firstReconnect) {
                    firstReconnect = false
                    return@collect
                }
                retryConnection()
            }
        }
        viewModelScope.launch {
            settings.settings.collect { s ->
                val prevToken = _state.value.jellyfinToken
                val prevUrl = _state.value.jellyfinUrl
                _state.update { it.copy(needsSetup = s.jellyfinToken.isBlank(), jellyfinUrl = s.jellyfinUrl, jellyfinToken = s.jellyfinToken, showContinueWatching = s.showContinueWatching, showRecentlyAdded = s.showRecentlyAdded, showMyList = s.showMyList, genreFilterEnabled = s.genreFilterEnabled, kidModeEnabled = s.kidModeEnabled) }
                // Any new token, not just the first: signing in again after a rejected token must
                // reload rather than wait for the next retry.
                val tokenChanged = prevToken != s.jellyfinToken && s.jellyfinToken.isNotBlank()
                val urlChanged = prevUrl != s.jellyfinUrl && s.jellyfinToken.isNotBlank()
                if ((tokenChanged || urlChanged) && _state.value.isOnline) {
                    loadLibrary()
                }
            }
        }
        viewModelScope.launch {
            downloadRepo.downloads.collect { downloads ->
                _state.update {
                    it.copy(
                        downloadStatuses = downloads.associateBy({ it.jellyfinId }, { it.status }),
                        downloadProgress = downloads.associateBy({ it.jellyfinId }, { it.progress }),
                        downloadThumbnails = downloads
                            .filter { d -> d.status == DownloadStatus.COMPLETE.name }
                            .sortedByDescending { d -> d.addedAt }
                            .mapNotNull { d -> d.thumbnailUri }
                            .take(4),
                        offlineLibraryArt = buildMap {
                            val recent = downloads
                                .filter { d -> d.status == DownloadStatus.COMPLETE.name && d.thumbnailUri != null }
                                .sortedByDescending { d -> d.addedAt }
                            recent.firstOrNull { d -> d.type == "Movie" }?.thumbnailUri
                                ?.let { put("offline_movies", it) }
                            recent.firstOrNull { d -> d.type == "Episode" }?.thumbnailUri
                                ?.let { put("offline_tv", it) }
                        },
                    )
                }
            }
        }
        viewModelScope.launch {
            favoriteRepo.favorites.collect { faves ->
                _state.update { s ->
                    s.copy(
                        favoriteIds = faves.map { it.jellyfinId }.toSet(),
                        favoriteItems = faves.map { fe ->
                            JellyfinItem(
                                id = fe.jellyfinId, name = fe.title, type = fe.type,
                                overview = null, year = null, communityRating = null,
                                runTimeTicks = null, seriesName = null, seasonName = null,
                                indexNumber = null, parentIndexNumber = null,
                                mediaSources = null, imageTags = null,
                                backdropImageTags = null, userData = null,
                            )
                        },
                    )
                }
            }
        }
    }

    private fun loadLibrary(isRefresh: Boolean = false) {
        libraryJob?.cancel()
        cancelLoadMore()
        libraryJob = viewModelScope.launch {
            val self = coroutineContext[Job]
            try {
                loadLibraryInner(isRefresh)
            } finally {
                // Cancellation skips the _state.update that normally clears these, which would
                // strand the grid spinner (and refresh()'s isRefreshing guard) on forever. Guarded
                // on identity so a cancelled predecessor can't clear flags its replacement — e.g.
                // the isRefreshing that refresh() sets just before cancelling — has already set.
                if (libraryJob === self) {
                    _state.update { s -> s.copy(isLoading = false, isRefreshing = false, isReconnecting = false) }
                }
            }
        }
    }

    private suspend fun loadLibraryInner(isRefresh: Boolean): Unit = coroutineScope {
        // Nothing to connect to yet. Calling the server anyway would fail, mark Jellyfin
        // unreachable and start the retry loop. Signing in reloads (see the settings collector).
        if (settings.currentSnapshot().jellyfinToken.isBlank()) return@coroutineScope
        if (!isRefresh) {
            _state.update { s -> s.copy(isLoading = true, items = emptyList(), totalCount = 0) }
        }
        jellyfinRepo.getLibraries()
            .onSuccess { libs ->
                librariesLoadedOnline = true
                _state.update { s -> s.copy(libraries = libs) }
                networkMonitor.reportServerReachable(true)
                // Launched as a child of this scope, not viewModelScope, so cancelling a stale
                // load also stops it writing stale resumeItems/recentlyAdded.
                launch { loadHomeRows() }
            }
            .onFailure { e ->
                // Reported through NetworkMonitor rather than set on local state directly: the
                // serverReachable mirror collector in init{} updates jellyfinAvailable, which the
                // reactive offline-libraries collector then picks up to rebuild `libraries` from
                // what's actually downloaded.
                networkMonitor.reportServerFailure(e)
                _state.update { s -> s.copy(isLoading = false, isRefreshing = false, resumeItems = emptyList(), recentlyAdded = emptyList()) }
                return@coroutineScope
            }
        val selectedLib = _state.value.libraries
            .find { lib -> lib.name == _state.value.selectedLibrary }
        val parentId = selectedLib?.id
        // Items and genre chips are independent of each other — fetch them concurrently instead
        // of paying for two sequential round trips.
        val itemsDeferred = async { fetchPage(startIndex = 0) }
        val fetchGenres = selectedLib != null && _state.value.genres.isEmpty()
        val genresDeferred = if (fetchGenres) async { jellyfinRepo.getGenres(parentId) } else null

        itemsDeferred.await()
            .onSuccess { response ->
                _state.update { s ->
                    s.copy(
                        items = response.Items,
                        totalCount = response.TotalRecordCount,
                        serverFiltered = true,
                        isLoading = false,
                        isRefreshing = false,
                    )
                }
            }
            .onFailure { e ->
                networkMonitor.reportServerFailure(e)
                _state.update { s -> s.copy(isLoading = false, isRefreshing = false) }
            }
        genresDeferred?.await()?.onSuccess { genres ->
            _state.update { s -> s.copy(genres = genres) }
        }
    }

    // One page of the selected library with the grid's genre, search, sort and Unwatched filter
    // applied server-side. They used to be applied client-side to the pages loaded so far, so
    // search missed anything past the first page or two and "Top Rated" only reordered those.
    private suspend fun fetchPage(startIndex: Int): Result<ItemsResponse> {
        val s = _state.value
        val selectedLib = s.libraries.find { lib -> lib.name == s.selectedLibrary }
        val types = when (selectedLib?.collectionType) {
            "movies" -> "Movie"
            "tvshows" -> "Series"
            else -> "Movie,Series"
        }
        val (sortBy, sortOrder) = when (s.sortOrder) {
            SortOrder.DEFAULT, SortOrder.ALPHABETICAL, SortOrder.UNWATCHED_FIRST -> "SortName" to "Ascending"
            SortOrder.YEAR_ASC -> "ProductionYear,SortName" to "Ascending"
            SortOrder.YEAR_DESC -> "ProductionYear,SortName" to "Descending"
            SortOrder.RATING_DESC -> "CommunityRating,SortName" to "Descending"
        }
        return jellyfinRepo.getItems(
            parentId = selectedLib?.id,
            types = types,
            startIndex = startIndex,
            searchTerm = s.searchQuery,
            filters = "IsUnplayed".takeIf { s.sortOrder == SortOrder.UNWATCHED_FIRST },
            genres = s.selectedGenre,
            sortBy = sortBy,
            sortOrder = sortOrder,
        )
    }

    // Re-fetches just the grid after a search/sort/genre change — not the libraries and home rows
    // a full loadLibrary() also reloads. Offline, displayItems filters the local items instead.
    private fun reloadItems() {
        if (_state.value.selectedLibrary == null ||
            !networkMonitor.isOnline.value || !_state.value.jellyfinAvailable
        ) return
        libraryJob?.cancel()
        cancelLoadMore()
        libraryJob = viewModelScope.launch {
            val self = coroutineContext[Job]
            _state.update { it.copy(isLoading = true, items = emptyList(), totalCount = 0) }
            try {
                fetchPage(startIndex = 0)
                    .onSuccess { response ->
                        _state.update {
                            it.copy(items = response.Items, totalCount = response.TotalRecordCount, serverFiltered = true)
                        }
                    }
                    .onFailure { e -> networkMonitor.reportServerFailure(e) }
            } finally {
                if (libraryJob === self) _state.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun cancelLoadMore() {
        loadMoreJob?.cancel()
        _state.update { it.copy(isLoadingMore = false) }
    }

    private suspend fun loadHomeRows() {
        jellyfinRepo.getResumeItems().onSuccess { items ->
            _state.update { it.copy(resumeItems = items) }
        }
        jellyfinRepo.getRecentlyAdded().onSuccess { items ->
            _state.update { it.copy(recentlyAdded = items) }
        }
    }

    // Re-checks the server now (Retry button, reconnect, app back in front) and restarts the
    // backoff from its shortest delay. Keeps what's on screen until the answer arrives.
    fun retryConnection() {
        _state.update { it.copy(isReconnecting = true) }
        retryGeneration.update { it + 1 }
        loadLibrary(isRefresh = true)
    }

    // Screen came back to the front — after the app was backgrounded, or returning from Settings
    // after signing in again. The backoff timer doesn't advance while the device sleeps, so it
    // could still be most of a minute from its next attempt.
    fun onForeground() {
        if (networkMonitor.isOnline.value && !_state.value.jellyfinAvailable) retryConnection()
    }

    fun refresh() {
        if (_state.value.isRefreshing) return
        _state.update { it.copy(isRefreshing = true) }
        loadLibrary(isRefresh = true)
    }

    fun loadMore() {
        if (_state.value.isLoadingMore || !_state.value.hasMore) return
        loadMoreJob = viewModelScope.launch {
            _state.update { it.copy(isLoadingMore = true) }
            fetchPage(startIndex = _state.value.items.size).onSuccess { response ->
                _state.update { s ->
                    s.copy(
                        items = s.items + response.Items,
                        totalCount = response.TotalRecordCount,
                        isLoadingMore = false,
                    )
                }
            }.onFailure {
                _state.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    private fun syntheticLibrariesFor(downloads: List<DownloadEntity>): List<JellyfinLibrary> = buildList {
        if (downloads.any { it.type == "Movie" })
            add(JellyfinLibrary(id = "offline_movies", name = "Movies", collectionType = "movies"))
        if (downloads.any { it.type == "Episode" })
            add(JellyfinLibrary(id = "offline_tv", name = "TV Shows", collectionType = "tvshows"))
    }

    private fun loadOfflineLibrary(libraryName: String) = viewModelScope.launch {
        _state.update { it.copy(isLoading = true) }
        val downloads = downloadRepo.completedDownloads.first()
        val collectionType = _state.value.libraries.find { it.name == libraryName }?.collectionType
        val items = when (collectionType) {
            "movies" -> downloads.filter { it.type == "Movie" }.map { it.toJellyfinItem() }
            "tvshows" -> {
                // Group by series name and look up each series from the cache so we navigate
                // to the real series DetailScreen (with seasons/episodes) rather than a flat list.
                downloads
                    .filter { it.type == "Episode" && it.seriesName != null }
                    .map { it.seriesName!! }
                    .distinct()
                    .map { seriesName ->
                        // Series cache row can be missing (e.g. it predates cacheParentSeriesIfMissing,
                        // or the cache was cleared) even though its episodes are downloaded. Falling
                        // back to a stub keeps the tile visible instead of silently dropping it — the
                        // offline season/episode lookups below key off `name`, not `id`, so a
                        // synthetic id is fine for navigation.
                        jellyfinRepo.getCachedSeriesByName(seriesName)
                            ?: JellyfinItem(
                                id = "offline-series-$seriesName",
                                name = seriesName,
                                type = "Series",
                                overview = null, year = null, communityRating = null, runTimeTicks = null,
                                seriesName = null, seasonName = null, indexNumber = null, parentIndexNumber = null,
                                mediaSources = null, imageTags = null, backdropImageTags = null, userData = null,
                            )
                    }
            }
            else -> downloads.map { it.toJellyfinItem() }
        }
        _state.update { s -> s.copy(items = items, totalCount = items.size, serverFiltered = false, isLoading = false) }
    }

    fun goHome() {
        searchJob?.cancel()
        _state.update { it.copy(selectedLibrary = null, items = emptyList(), totalCount = 0, genres = emptyList(), selectedGenre = null, searchQuery = "") }
    }

    fun selectLibrary(name: String?) {
        // The search box belongs to one library; it used to carry over into the next one opened.
        searchJob?.cancel()
        _state.update { it.copy(selectedLibrary = name, items = emptyList(), totalCount = 0, genres = emptyList(), selectedGenre = null, searchQuery = "") }
        if (name != null) {
            // Read networkMonitor.isOnline.value directly, not _state.value.isOnline: the state
            // field defaults to true and is only synced by an async collector launched in init,
            // so a cold-start tap racing that collector could take the live path while genuinely
            // offline (same class of bug as DetailViewModel's loadItem/selectSeason).
            if (networkMonitor.isOnline.value && _state.value.jellyfinAvailable) loadLibrary()
            else loadOfflineLibrary(name)
        }
    }

    fun setFeatured(item: JellyfinItem) {
        _state.update { it.copy(featuredItem = item) }
    }

    fun setSearchQuery(query: String) {
        if (query == _state.value.searchQuery) return
        _state.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(300)
            reloadItems()
        }
    }

    fun setSortOrder(order: SortOrder) {
        if (order == _state.value.sortOrder) return
        _state.update { it.copy(sortOrder = order) }
        reloadItems()
    }

    // Genre filtering is server-side (results are paginated), so changing it reloads the library
    fun setGenre(genre: String?) {
        if (_state.value.selectedGenre == genre) return
        _state.update { it.copy(selectedGenre = genre) }
        reloadItems()
    }

    fun openGlobalSearch() {
        _state.update { it.copy(globalSearchActive = true, globalSearchQuery = "", globalSearchResults = emptyList()) }
    }

    fun closeGlobalSearch() {
        globalSearchJob?.cancel()
        _state.update { it.copy(globalSearchActive = false, globalSearchQuery = "", globalSearchResults = emptyList(), isGlobalSearching = false) }
    }

    private var globalSearchJob: Job? = null

    fun setGlobalSearchQuery(query: String) {
        _state.update { it.copy(globalSearchQuery = query) }
        globalSearchJob?.cancel()
        if (query.isBlank()) {
            _state.update { it.copy(globalSearchResults = emptyList(), isGlobalSearching = false) }
            return
        }
        globalSearchJob = viewModelScope.launch {
            delay(300)
            _state.update { it.copy(isGlobalSearching = true) }
            jellyfinRepo.getItems(
                types = "Movie,Series,Episode",
                searchTerm = query,
                limit = 60,
            ).onSuccess { response ->
                _state.update { it.copy(globalSearchResults = response.Items, isGlobalSearching = false) }
            }.onFailure {
                _state.update { it.copy(isGlobalSearching = false) }
            }
        }
    }

    fun posterUrl(itemId: String) =
        JellyfinImageHelper.primaryImageUrl(_state.value.jellyfinUrl, itemId)

    fun backdropUrl(itemId: String) =
        JellyfinImageHelper.backdropImageUrl(_state.value.jellyfinUrl, itemId)

    fun libraryBackdropUrl(libraryId: String) =
        // Libraries use Primary image; backdrop index 0 as fallback
        "${_state.value.jellyfinUrl}/Items/$libraryId/Images/Primary?fillWidth=600&quality=85"

    private fun DownloadEntity.toJellyfinItem() = JellyfinItem(
        id = jellyfinId, name = title, type = type,
        overview = overview, year = year, communityRating = null,
        runTimeTicks = runtimeMinutes?.let { it.toLong() * 600_000_000L },
        seriesName = seriesName, seasonName = null,
        indexNumber = null, parentIndexNumber = null,
        mediaSources = if (localPath.isNotBlank()) listOf(
            MediaSource(id = jellyfinId, path = playbackUri(), size = sizeBytes,
                        container = "mp4", mediaStreams = null)
        ) else null,
        imageTags = null,
        backdropImageTags = null,
        userData = UserData(playbackPositionTicks = null, played = isWatched, playCount = 0),
    )
}

// ─── Detail ViewModel ─────────────────────────────────────────────────────────

data class DetailState(
    // Download folders for the "Save to" choice in the quality dialog.
    val downloadFolders: List<com.fuzzymistborn.jellyjar.data.repository.FolderInfo> = emptyList(),
    val lastDownloadFolder: String? = null,
    val item: JellyfinItem? = null,
    val download: DownloadEntity? = null,
    val episodeDownloads: Map<String, DownloadEntity> = emptyMap(),
    val seasonDownloadProgress: Map<String, Float> = emptyMap(),
    val seasonEpisodeIds: Map<String, List<String>> = emptyMap(),
    val seasons: List<com.fuzzymistborn.jellyjar.model.JellyfinItem> = emptyList(),
    val selectedSeasonIndex: Int? = null,
    val episodes: List<com.fuzzymistborn.jellyjar.model.JellyfinItem> = emptyList(),
    val isLoadingEpisodes: Boolean = false,
    val isLoading: Boolean = false,
    val isOnline: Boolean = true,
    val isWifi: Boolean = true,
    val streamOverCellular: Boolean = false,
    val error: String? = null,
    val downloadError: String? = null,
    val jellyfinUrl: String = "",
    val jellyfinToken: String = "",
    val episodeViewGrid: Boolean = false,
    val streamPositionMs: Long = 0L,
    val isFavorite: Boolean = false,
    val isPlayed: Boolean = false,
    val kidModeEnabled: Boolean = false,
    // Series only: the episode the hero's Play/Resume button offers.
    val nextUp: com.fuzzymistborn.jellyjar.model.JellyfinItem? = null,
) {
    // Streaming/direct-play requires Wi-Fi unless the user opted into cellular streaming;
    // library browsing and download-queueing stay gated on plain isOnline.
    val canStream: Boolean get() = isOnline && (isWifi || streamOverCellular)
}

@HiltViewModel
class DetailViewModel @Inject constructor(
    private val jellyfinRepo: JellyfinRepository,
    private val downloadRepo: DownloadRepository,
    private val settings: SettingsRepository,
    private val networkMonitor: NetworkMonitor,
    private val favoriteRepo: com.fuzzymistborn.jellyjar.data.repository.FavoriteRepository,
    private val storage: com.fuzzymistborn.jellyjar.data.repository.DownloadStorage,
) : ViewModel() {

    private val _state = MutableStateFlow(DetailState())
    val state: StateFlow<DetailState> = _state.asStateFlow()
    private var loadItemJob: Job? = null
    private var currentItemId: String? = null

    init {
        viewModelScope.launch {
            combine(
                networkMonitor.isOnline,
                networkMonitor.serverReachable,
                networkMonitor.isWifi,
                settings.settings.map { it.streamOverCellular },
            ) { online, reachable, wifi, overCellular -> Triple(online && reachable, wifi, overCellular) }
                // "Online" here gates Download/Stream: a device on Wi-Fi with the Jellyfin server
                // down can't do either, so don't offer them.
                .collect { (online, wifi, overCellular) ->
                    _state.update { it.copy(isOnline = online, isWifi = wifi, streamOverCellular = overCellular) }
                }
        }
        viewModelScope.launch {
            settings.settings.map { it.kidModeEnabled }.distinctUntilChanged().collect { kidMode ->
                _state.update { it.copy(kidModeEnabled = kidMode) }
            }
        }
        viewModelScope.launch {
            storage.folderInfos.collect { infos -> _state.update { it.copy(downloadFolders = infos) } }
        }
        viewModelScope.launch {
            settings.settings.map { it.lastDownloadFolder }.distinctUntilChanged().collect { folder ->
                _state.update { it.copy(lastDownloadFolder = folder) }
            }
        }
        viewModelScope.launch {
            networkMonitor.reconnected.collect {
                currentItemId?.let { loadItem(it) }
            }
        }
        viewModelScope.launch {
            favoriteRepo.favoriteIds.collect { ids ->
                _state.update { it.copy(isFavorite = it.item?.id in ids) }
            }
        }
    }

    fun loadItem(itemId: String) {
        currentItemId = itemId
        loadItemJob?.cancel()
        loadItemJob = viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }
            settings.settings.first().also { s ->
                _state.update { it.copy(jellyfinUrl = s.jellyfinUrl, jellyfinToken = s.jellyfinToken, episodeViewGrid = s.episodeViewGrid) }
            }
            val savedPositionMs = downloadRepo.getPlaybackPosition(itemId)
            _state.update { it.copy(streamPositionMs = savedPositionMs) }
            // Offline (or force-offline) must skip the live call entirely rather than only
            // falling back on failure — a reachable Jellyfin server would otherwise return every
            // season unfiltered, bypassing loadOfflineSeasons' downloads-only filtering. Read
            // networkMonitor.isOnline.value directly rather than _state.value.isOnline: the state
            // field is only synced by an async collector launched in init and can still hold its
            // default `true` in a cold-start race, whereas NetworkMonitor's StateFlow is always
            // current the moment it's constructed.
            if (!networkMonitor.isOnline.value) {
                loadOfflineItem(itemId)
            } else {
                jellyfinRepo.getItem(itemId)
                    .onSuccess { item ->
                        networkMonitor.reportServerReachable(true)
                        val isFav = favoriteRepo.isFavorite(item.id)
                        _state.update { it.copy(item = item, isLoading = false, isFavorite = isFav, isPlayed = item.userData?.played == true) }
                        if (item.type == "Series") {
                            loadSeasons(itemId)
                            loadNextUp(itemId)
                        }
                    }
                    .onFailure { e ->
                        // Reports through NetworkMonitor so the Library screen (and any other
                        // screen) reflects "server unreachable" immediately, instead of only this
                        // screen falling back to its offline cache.
                        networkMonitor.reportServerFailure(e)
                        loadOfflineItem(itemId)
                    }
            }
            // Watch all download statuses (movie + episodes)
            downloadRepo.downloads
                .collect { allDownloads ->
                    val thisItem = allDownloads.find { it.jellyfinId == itemId }
                    val epMap = allDownloads
                        .filter { it.jellyfinId != itemId }
                        .associateBy { it.jellyfinId }
                    _state.update { it.copy(download = thisItem, episodeDownloads = epMap) }
                }
        }
    }

    // loadOfflineLibrary's TV Shows tile falls back to a synthetic "offline-series-$seriesName"
    // id when no cached_items "Series" row exists for a series whose episodes are still
    // downloaded (e.g. the cache row was pruned independently of the downloads table). That id
    // was never persisted, so getCachedItem's by-id lookup always misses it — handle it directly
    // by name instead of erroring out with "Unavailable offline".
    private suspend fun loadOfflineItem(itemId: String) {
        val syntheticSeriesName = itemId.removePrefix("offline-series-").takeIf { itemId.startsWith("offline-series-") }
        if (syntheticSeriesName != null) {
            val stub = JellyfinItem(
                id = itemId, name = syntheticSeriesName, type = "Series",
                overview = null, year = null, communityRating = null, runTimeTicks = null,
                seriesName = null, seasonName = null, indexNumber = null, parentIndexNumber = null,
                mediaSources = null, imageTags = null, backdropImageTags = null, userData = null,
            )
            _state.update { it.copy(item = stub, isLoading = false, error = null) }
            loadOfflineSeasons(syntheticSeriesName)
            return
        }
        val cached = jellyfinRepo.getCachedItem(itemId)
        if (cached != null) {
            _state.update { it.copy(item = cached, isLoading = false, error = null) }
            if (cached.type == "Series") loadOfflineSeasons(cached.name)
        } else {
            _state.update { it.copy(isLoading = false, error = "Unavailable offline") }
        }
    }

    fun refreshStreamPosition(itemId: String) = viewModelScope.launch {
        _state.update { it.copy(streamPositionMs = downloadRepo.getPlaybackPosition(itemId)) }
    }

    // Remembers the dialog's "Save to" choice as the next default. Only when the dialog actually
    // offered one (more than one folder), so a single-folder setup never overwrites it.
    private fun rememberFolder(folder: String?) {
        if (_state.value.downloadFolders.size > 1) viewModelScope.launch { settings.saveLastDownloadFolder(folder) }
    }

    fun queueEpisodeDownload(episode: JellyfinItem, preset: String, targetFolder: String? = null) = viewModelScope.launch {
        rememberFolder(targetFolder)
        val mediaPath = episode.mediaSources.richestAudioSource()?.path ?: return@launch
        downloadRepo.queueTranscode(episode, preset, mediaPath, targetFolder).onFailure {
            _state.update { s -> s.copy(downloadError = "Couldn't start download: ${it.message ?: "unknown error"}") }
        }
    }

    fun queueSeasonDownload(seasonId: String, preset: String, targetFolder: String? = null) = viewModelScope.launch {
        rememberFolder(targetFolder)
        // Show indeterminate progress while fetching episode list
        _state.update { it.copy(seasonDownloadProgress = it.seasonDownloadProgress + (seasonId to 0f)) }
        jellyfinRepo.getItems(parentId = seasonId, types = "Episode").onSuccess { response ->
            val result = downloadRepo.queueEpisodes(response.Items, preset, targetFolder) { done, total ->
                val progress = (done.toFloat() / total) * 100f
                _state.update { it.copy(seasonDownloadProgress = it.seasonDownloadProgress + (seasonId to progress)) }
            }
            // Clear progress indicator once all queued
            _state.update {
                it.copy(
                    seasonDownloadProgress = it.seasonDownloadProgress - seasonId,
                    downloadError = result.errorMessage() ?: it.downloadError,
                )
            }
        }.onFailure {
            _state.update { it.copy(seasonDownloadProgress = it.seasonDownloadProgress - seasonId) }
        }
    }

    private fun loadNextUp(seriesId: String) = viewModelScope.launch {
        jellyfinRepo.getNextUp(seriesId).onSuccess { ep ->
            // Next Up is empty for a series nobody has started, which left it with no Play button.
            // Fall back to its first episode, skipping Specials (season 0) when there's a real season.
            val first = ep ?: run {
                val seasons = jellyfinRepo.getItems(parentId = seriesId, types = "Season")
                    .getOrNull()?.Items.orEmpty()
                val season = seasons.firstOrNull { (it.indexNumber ?: 0) > 0 } ?: seasons.firstOrNull()
                season?.let {
                    jellyfinRepo.getItems(parentId = it.id, types = "Episode", limit = 1).getOrNull()?.Items?.firstOrNull()
                }
            }
            _state.update { it.copy(nextUp = first) }
        }
    }

    private fun loadSeasons(seriesId: String) = viewModelScope.launch {
        jellyfinRepo.getItems(parentId = seriesId, types = "Season")
            .onSuccess { response ->
                _state.update { it.copy(seasons = response.Items) }
                loadSeasonEpisodeIds(response.Items)
            }
            .onFailure {
                val seriesName = _state.value.item?.name ?: return@launch
                loadOfflineSeasons(seriesName)
            }
    }

    // Offline, "cached" (ever viewed while online) and "downloaded" (actually playable offline)
    // are different sets — getCachedSeasonsBySeriesName/getCachedEpisodesBySeriesAndSeason return
    // every season/episode this device has ever seen metadata for, not just what's downloaded.
    // Restricting to downloadRepo's completed set is what makes "only season 1 downloaded" show
    // only season 1 while offline, instead of every season the server ever listed.
    private suspend fun downloadedEpisodeIdsFor(seriesName: String): Set<String> =
        downloadRepo.completedDownloads.first()
            .filter { it.type == "Episode" && it.seriesName == seriesName }
            .map { it.jellyfinId }
            .toSet()

    // Builds the season list from downloaded Episode rows (getDownloadedSeasonNumbers), not from
    // cached Season-type rows (getCachedSeasonsBySeriesName) — the latter depends on a Season
    // row's own seriesName column, which is only populated if the season list was fetched online
    // and is unverified to be reliably set by Jellyfin on Season API objects. Episode.seriesName is
    // proven reliable elsewhere in this app, so deriving season identity from episodes instead
    // guarantees a season with a real completed download always shows up. Any matching cached
    // Season row is used only for cosmetic enrichment (poster art, overview) when it happens to
    // exist; a synthetic stub covers the case where it doesn't.
    private fun loadOfflineSeasons(seriesName: String) = viewModelScope.launch {
        val seasonNumbers = jellyfinRepo.getDownloadedSeasonNumbers(seriesName)
        val cachedSeasonsByNumber = jellyfinRepo.getCachedSeasonsBySeriesName(seriesName).associateBy { it.indexNumber }
        val seasons = seasonNumbers.map { num ->
            cachedSeasonsByNumber[num] ?: JellyfinItem(
                id = "offline-season-$seriesName-$num", name = "Season $num", type = "Season",
                overview = null, year = null, communityRating = null, runTimeTicks = null,
                seriesName = seriesName, seasonName = null, indexNumber = num, parentIndexNumber = null,
                mediaSources = null, imageTags = null, backdropImageTags = null, userData = null,
            )
        }
        val idsBySeason = seasons.associate { season ->
            val num = season.indexNumber
            val episodes = if (num != null) jellyfinRepo.getCachedEpisodesBySeriesAndSeason(seriesName, num) else emptyList()
            season.id to episodes.map { it.id }
        }
        _state.update { it.copy(seasons = seasons, seasonEpisodeIds = idsBySeason) }
    }

    // Fetches each season's episode IDs so poster cards can show a "downloaded X/Y" rollup.
    // Also warms the offline cache for these episodes as a side effect of getItems().
    private fun loadSeasonEpisodeIds(seasons: List<JellyfinItem>) = viewModelScope.launch {
        val idsBySeason = seasons.map { season ->
            async {
                val episodes = jellyfinRepo.getItems(parentId = season.id, types = "Episode").getOrNull()?.Items ?: emptyList()
                season.id to episodes.map { it.id }
            }
        }.awaitAll().toMap()
        _state.update { it.copy(seasonEpisodeIds = idsBySeason) }
    }

    fun selectSeason(index: Int) = viewModelScope.launch {
        _state.update { it.copy(selectedSeasonIndex = index, isLoadingEpisodes = true) }
        val season = _state.value.seasons.getOrNull(index) ?: return@launch

        suspend fun loadOfflineEpisodes() {
            val seriesName = _state.value.item?.name ?: run {
                _state.update { it.copy(isLoadingEpisodes = false) }
                return
            }
            val seasonNumber = season.indexNumber ?: run {
                _state.update { it.copy(isLoadingEpisodes = false) }
                return
            }
            val downloadedIds = downloadedEpisodeIdsFor(seriesName)
            val episodes = jellyfinRepo.getCachedEpisodesBySeriesAndSeason(seriesName, seasonNumber)
                .filter { it.id in downloadedIds }
            _state.update { it.copy(episodes = episodes, isLoadingEpisodes = false) }
        }

        // Same as loadItem: offline must skip the live call entirely, not just fall back on
        // failure, or a reachable server returns every episode unfiltered. Read
        // networkMonitor.isOnline.value directly for the same cold-start-race reason as loadItem.
        if (!networkMonitor.isOnline.value) {
            loadOfflineEpisodes()
            return@launch
        }
        jellyfinRepo.getItems(parentId = season.id, types = "Episode")
            .onSuccess { response ->
                _state.update { it.copy(episodes = response.Items, isLoadingEpisodes = false) }
            }
            .onFailure { loadOfflineEpisodes() }
    }

    // targetFolder = the "Save to" choice; null lets the app pick (priority order, series together).
    fun queueDownload(preset: String, targetFolder: String? = null) = viewModelScope.launch {
        rememberFolder(targetFolder)
        val item = _state.value.item ?: return@launch
        val mediaPath = item.mediaSources.richestAudioSource()?.path ?: return@launch
        downloadRepo.queueTranscode(item, preset, mediaPath, targetFolder).onFailure {
            _state.update { s -> s.copy(downloadError = "Couldn't start download: ${it.message ?: "unknown error"}") }
        }
    }

    fun deleteDownload(itemId: String) = viewModelScope.launch {
        downloadRepo.deleteDownload(itemId)
    }

    fun retryDownload(itemId: String) = viewModelScope.launch {
        val entity = downloadRepo.findById(itemId) ?: return@launch
        downloadRepo.retryTranscode(entity).onFailure {
            _state.update { s -> s.copy(downloadError = "Couldn't retry download: ${it.message ?: "unknown error"}") }
        }
    }

    fun clearDownloadError() = _state.update { it.copy(downloadError = null) }

    fun toggleFavorite() = viewModelScope.launch {
        val item = _state.value.item ?: return@launch
        favoriteRepo.toggle(item)
    }

    fun togglePlayed() = viewModelScope.launch {
        val item = _state.value.item ?: return@launch
        val nowPlayed = !_state.value.isPlayed
        if (nowPlayed) jellyfinRepo.markPlayed(item.id)
        else jellyfinRepo.markUnplayed(item.id)
        // Jellyfin drops the resume position either way; drop the local one too, or Resume kept
        // offering the old spot (it wins over the server's position) after marking the title
        // watched or unwatched.
        downloadRepo.updatePlaybackPosition(item.id, 0L)
        _state.update {
            it.copy(
                isPlayed = nowPlayed,
                streamPositionMs = 0L,
                item = it.item?.copy(
                    userData = it.item.userData?.copy(playbackPositionTicks = 0L, played = nowPlayed),
                ),
            )
        }
    }

    fun toggleEpisodeView() = viewModelScope.launch {
        val newValue = !_state.value.episodeViewGrid
        _state.update { it.copy(episodeViewGrid = newValue) }
        settings.saveEpisodeViewGrid(newValue)
    }

    fun backdropUrl(itemId: String) =
        JellyfinImageHelper.backdropImageUrl(_state.value.jellyfinUrl, itemId)

    suspend fun streamUrl(itemId: String) = jellyfinRepo.getStreamUrl(itemId)

    fun posterUrl(itemId: String) =
        JellyfinImageHelper.primaryImageUrl(_state.value.jellyfinUrl, itemId)

    fun thumbnailUrl(itemId: String) =
        JellyfinImageHelper.primaryImageUrl(_state.value.jellyfinUrl, itemId, maxWidth = 500)
}

data class JobSummary(
    val title: String,
    val status: String,
    val preset: String,
    val progress: Float,
)

data class AdminState(
    val jellyfinUrl: String = "",
    val username: String = "",
    val password: String = "",
    val shimUrl: String = "",
    // Configured download folders in priority order, with live space/availability.
    val folderStorage: List<com.fuzzymistborn.jellyjar.data.repository.FolderStorage> = emptyList(),
    val folderError: String? = null,
    val isPinEnabled: Boolean = false,
    val adminPinGraceMinutes: Int = 5,
    val settingsLoaded: Boolean = false,
    val hasCredentials: Boolean = false,
    // Who the saved sign-in belongs to; blank until known (see checkJellyfinConnection).
    val jellyfinUserName: String = "",
    // Avatar URL for the signed-in user; blank until signed in. A user with no picture 404s and
    // the Admin header falls back to the generic icon.
    val jellyfinAvatarUrl: String = "",
    val isAuthenticated: Boolean = false,
    val isAuthenticating: Boolean = false,
    val isCheckingConnection: Boolean = false,
    // Last check reached Jellyfin but it rejected the saved token.
    val authExpired: Boolean = false,
    val authError: String? = null,
    val isTestingShim: Boolean = false,
    val shimOk: Boolean? = null,
    val shimVersion: String? = null,
    val storageInfo: String? = null,
    val activeJobs: List<JobSummary> = emptyList(),
    val wifiOnly: Boolean = false,
    val streamOverCellular: Boolean = false,
    val showContinueWatching: Boolean = true,
    val showRecentlyAdded: Boolean = true,
    val showMyList: Boolean = true,
    val autoPlayNextEpisode: Boolean = true,
    val playbackGesturesEnabled: Boolean = true,
    val introSkipEnabled: Boolean = true,
    val trickplayEnabled: Boolean = true,
    val playbackStatsEnabled: Boolean = true,
    val genreFilterEnabled: Boolean = true,
    val maxConcurrentDownloads: Int = 1,
    val playbackQuality: com.fuzzymistborn.jellyjar.model.PlaybackQuality = com.fuzzymistborn.jellyjar.model.PlaybackQuality.AUTO,
    val forceOfflineMode: Boolean = false,
    val kidModeEnabled: Boolean = false,
    val episodeStreakLimit: Int = 0,
    val dailyLimitMinutes: Int = 0,
    val screenTimeUsedTodayMs: Long = 0L,
    val isDiscovering: Boolean = false,
    val discoveredServers: List<com.fuzzymistborn.jellyjar.util.DiscoveredJellyfinServer> = emptyList(),
    val discoverError: String? = null,
    val isQuickConnecting: Boolean = false,
    val quickConnectCode: String? = null,
    val quickConnectError: String? = null,
)

@HiltViewModel
class AdminViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val jellyfinRepo: JellyfinRepository,
    private val downloadRepo: DownloadRepository,
    private val storage: com.fuzzymistborn.jellyjar.data.repository.DownloadStorage,
    private val shimApi: com.fuzzymistborn.jellyjar.api.ShimApiService,
    private val okHttpClient: okhttp3.OkHttpClient,
    private val discoveryService: com.fuzzymistborn.jellyjar.util.JellyfinDiscoveryService,
    private val screenTime: com.fuzzymistborn.jellyjar.data.repository.ScreenTimeManager,
    private val networkMonitor: NetworkMonitor,
) : ViewModel() {

    private val _state = MutableStateFlow(AdminState())
    val state: StateFlow<AdminState> = _state.asStateFlow()

    // While the user is editing a URL field, the settings Flow must not clobber the typed text
    // with the stored value (any other setting being saved re-emits the whole preferences map).
    private var jellyfinUrlDirty = false
    private var shimUrlDirty = false

    init {
        viewModelScope.launch {
            settings.settings.collect { s ->
                val hasCredentials = s.jellyfinToken.isNotBlank()
                val urlChanged = _state.value.jellyfinUrl != s.jellyfinUrl
                _state.update {
                    it.copy(
                        jellyfinUrl = if (jellyfinUrlDirty) it.jellyfinUrl else s.jellyfinUrl,
                        shimUrl = if (shimUrlDirty) it.shimUrl else s.shimUrl,
                        isPinEnabled = s.isPinEnabled,
                        adminPinGraceMinutes = s.adminPinGraceMinutes,
                        hasCredentials = hasCredentials,
                        jellyfinUserName = s.jellyfinUserName,
                        jellyfinAvatarUrl = if (hasCredentials && s.jellyfinUserId.isNotBlank())
                            JellyfinImageHelper.userAvatarUrl(s.jellyfinUrl, s.jellyfinUserId) else "",
                        settingsLoaded = true,
                        wifiOnly = s.wifiOnly,
                        streamOverCellular = s.streamOverCellular,
                        showContinueWatching = s.showContinueWatching,
                        showRecentlyAdded = s.showRecentlyAdded,
                        showMyList = s.showMyList,
                        autoPlayNextEpisode = s.autoPlayNextEpisode,
                        playbackGesturesEnabled = s.playbackGesturesEnabled,
                        introSkipEnabled = s.introSkipEnabled,
                        trickplayEnabled = s.trickplayEnabled,
                        playbackStatsEnabled = s.playbackStatsEnabled,
                        genreFilterEnabled = s.genreFilterEnabled,
                        maxConcurrentDownloads = s.maxConcurrentDownloads,
                        playbackQuality = s.playbackQuality,
                        forceOfflineMode = s.forceOfflineMode,
                        kidModeEnabled = s.kidModeEnabled,
                        episodeStreakLimit = s.episodeStreakLimit,
                        dailyLimitMinutes = s.dailyLimitMinutes,
                    )
                }
                refreshStorageInfo()
                if (hasCredentials && urlChanged) checkJellyfinConnection()
            }
        }
        viewModelScope.launch {
            settings.screenTimeUsage.collect { usage ->
                val usedToday = usage.forDate(java.time.LocalDate.now().toString()).usedMs
                _state.update { it.copy(screenTimeUsedTodayMs = usedToday) }
            }
        }
        // An SD card being inserted or ejected changes what each folder can hold.
        viewModelScope.launch { storage.unavailableFolders.collect { refreshStorageInfo() } }
        viewModelScope.launch {
            downloadRepo.downloads.collect { downloads ->
                _state.update {
                    it.copy(activeJobs = downloads
                        .filter { d -> d.status !in listOf("COMPLETE", "FAILED") }
                        .map { d -> JobSummary(d.title, d.status, d.preset, d.progress) }
                    )
                }
                refreshStorageInfo()
            }
        }
    }

    fun setJellyfinUrl(v: String) {
        jellyfinUrlDirty = true
        _state.update { it.copy(jellyfinUrl = v) }
    }

    // Clears the dirty flag so the settings Flow can resync the field once the user stops
    // editing it, even if they never tap Authenticate (mirrors commitShimUrl's role for the
    // Press URL). Does not persist anything — the Jellyfin URL is only saved together with
    // credentials via authenticate().
    fun commitJellyfinUrl() {
        jellyfinUrlDirty = false
    }
    fun setUsername(v: String) = _state.update { it.copy(username = v) }
    fun setPassword(v: String) = _state.update { it.copy(password = v) }
    fun setShimUrl(v: String) {
        shimUrlDirty = true
        _state.update { it.copy(shimUrl = v) }
    }

    // Persists the Press URL (with scheme applied). Called on field focus loss, before a
    // connection test, and on leaving the screen — there is no explicit Save button.
    fun commitShimUrl() {
        if (!shimUrlDirty) return
        shimUrlDirty = false
        val url = ensureScheme(_state.value.shimUrl)
        _state.update { it.copy(shimUrl = url) }
        viewModelScope.launch { settings.saveShimUrl(url) }
    }
    fun addDownloadFolder(uri: android.net.Uri) {
        viewModelScope.launch {
            val folders = settings.currentSnapshot().downloadFolders
            val added = uri.toString()
            if (added !in folders) {
                // A folder inside (or around) another configured one would make "which folder is
                // this download in" ambiguous.
                val overlap = folders.firstOrNull { storage.treesOverlap(it, added) }
                if (overlap != null) {
                    _state.update {
                        it.copy(folderError = "That folder overlaps one that's already a download folder. Pick a separate location.")
                    }
                    return@launch
                }
                val granted = runCatching { storage.takeGrant(uri) }
                if (granted.isFailure) {
                    _state.update { it.copy(folderError = "Couldn't get access to that folder. Try picking it again.") }
                    return@launch
                }
                settings.saveDownloadFolders(folders + added)
            }
            _state.update { it.copy(folderError = null) }
            downloadRepo.backfillStorageRoots()
            refreshStorageInfo()
        }
    }

    fun removeDownloadFolder(uri: String) {
        viewModelScope.launch {
            val row = _state.value.folderStorage.firstOrNull { it.info.uri == uri }
            val using = downloadRepo.downloadsUsingFolder(uri)
            if (using > 0) {
                // The grant is the only thing that lets the app read these files back, and
                // queued downloads that asked for this folder would silently go elsewhere.
                _state.update {
                    it.copy(folderError = "$using download(s) are stored in or headed for ${row?.info?.label ?: "this folder"}. " +
                        "Move, delete or wait for them before removing it.")
                }
                return@launch
            }
            settings.saveDownloadFolders(settings.currentSnapshot().downloadFolders - uri)
            storage.releaseGrant(uri)
            _state.update { it.copy(folderError = null) }
            refreshStorageInfo()
        }
    }

    fun moveDownloadFolder(uri: String, delta: Int) {
        viewModelScope.launch {
            val folders = settings.currentSnapshot().downloadFolders.toMutableList()
            val from = folders.indexOf(uri)
            val to = from + delta
            if (from < 0 || to !in folders.indices) return@launch
            folders.add(to, folders.removeAt(from))
            settings.saveDownloadFolders(folders)
            refreshStorageInfo()
        }
    }

    fun authenticate() = viewModelScope.launch {
        _state.update { it.copy(isAuthenticating = true, authError = null) }
        jellyfinRepo.authenticate(
            url = ensureScheme(_state.value.jellyfinUrl),
            username = _state.value.username,
            password = _state.value.password,
            deviceId = settings.deviceIdForSignIn(),
        ).onSuccess { result ->
            settings.saveJellyfinAuth(ensureScheme(_state.value.jellyfinUrl), result.userId, result.username, result.token, result.deviceId)
            jellyfinUrlDirty = false
            networkMonitor.reportServerReachable(true)
            _state.update { it.copy(isAuthenticating = false, hasCredentials = true, isAuthenticated = true, authExpired = false) }
        }.onFailure { e ->
            _state.update { it.copy(isAuthenticating = false, isAuthenticated = false, authError = e.message) }
        }
    }

    private var quickConnectJob: Job? = null

    // Starts a QuickConnect session and polls the server every 2s (Jellyfin's own web client
    // uses the same interval) until the user approves the code in another session, or ~5 minutes
    // pass and the secret expires server-side.
    fun startQuickConnect() {
        quickConnectJob?.cancel()
        val url = ensureScheme(_state.value.jellyfinUrl)
        if (url.isBlank()) {
            _state.update { it.copy(quickConnectError = "Enter a server URL first") }
            return
        }
        _state.update { it.copy(isQuickConnecting = true, quickConnectCode = null, quickConnectError = null) }
        quickConnectJob = viewModelScope.launch {
            val deviceId = settings.deviceIdForSignIn()
            val initResult = jellyfinRepo.initiateQuickConnect(url, deviceId)
            val session = initResult.getOrElse { e ->
                _state.update { it.copy(isQuickConnecting = false, quickConnectError = e.message ?: "Quick Connect is not available on this server") }
                return@launch
            }
            _state.update { it.copy(quickConnectCode = session.Code) }
            val deadline = System.currentTimeMillis() + 5 * 60 * 1000
            while (System.currentTimeMillis() < deadline) {
                delay(2000)
                val poll = jellyfinRepo.pollQuickConnect(url, session.Secret, deviceId).getOrElse { e ->
                    _state.update { it.copy(isQuickConnecting = false, quickConnectCode = null, quickConnectError = e.message) }
                    return@launch
                }
                if (poll.Authenticated) {
                    jellyfinRepo.authenticateWithQuickConnect(url, session.Secret, deviceId)
                        .onSuccess { result ->
                            settings.saveJellyfinAuth(url, result.userId, result.username, result.token, result.deviceId)
                            jellyfinUrlDirty = false
                            networkMonitor.reportServerReachable(true)
                            _state.update {
                                it.copy(
                                    isQuickConnecting = false,
                                    quickConnectCode = null,
                                    hasCredentials = true,
                                    isAuthenticated = true,
                                    authExpired = false,
                                )
                            }
                        }
                        .onFailure { e ->
                            _state.update { it.copy(isQuickConnecting = false, quickConnectCode = null, quickConnectError = e.message) }
                        }
                    return@launch
                }
            }
            _state.update { it.copy(isQuickConnecting = false, quickConnectCode = null, quickConnectError = "Quick Connect code expired") }
        }
    }

    fun cancelQuickConnect() {
        quickConnectJob?.cancel()
        quickConnectJob = null
        _state.update { it.copy(isQuickConnecting = false, quickConnectCode = null, quickConnectError = null) }
    }

    // Performs a real call to Jellyfin (not just "do we have a saved token") so the Admin
    // "Connected" indicator matches what the Home screen actually experiences.
    private var userNameLookupStarted = false

    fun checkJellyfinConnection() = viewModelScope.launch {
        if (!_state.value.hasCredentials) {
            _state.update { it.copy(isAuthenticated = false) }
            return@launch
        }
        _state.update { it.copy(isCheckingConnection = true) }
        // Shared with NetworkMonitor so the home screen picks up the answer too, instead of
        // staying on "unreachable" until its own next retry.
        jellyfinRepo.getLibraries()
            .onSuccess {
                networkMonitor.reportServerReachable(true)
                _state.update { it.copy(isCheckingConnection = false, isAuthenticated = true, authExpired = false, authError = null) }
                // Sign-ins from before the name was stored: look it up once. Several checks can
                // overlap when the screen opens, so only the first one asks.
                if (_state.value.jellyfinUserName.isBlank() && !userNameLookupStarted) {
                    userNameLookupStarted = true
                    jellyfinRepo.getCurrentUser()
                        .onSuccess { user -> settings.saveJellyfinUserName(user.Name) }
                        .onFailure { userNameLookupStarted = false }
                }
            }
            .onFailure { e ->
                networkMonitor.reportServerFailure(e)
                val expired = e is retrofit2.HttpException && e.code() == 401
                _state.update {
                    it.copy(
                        isCheckingConnection = false,
                        isAuthenticated = false,
                        authExpired = expired,
                        authError = if (expired) "The server rejected the saved sign-in. Sign in again." else e.message,
                    )
                }
            }
    }

    fun testShim() = viewModelScope.launch {
        commitShimUrl()
        _state.update { it.copy(isTestingShim = true, shimOk = null, shimVersion = null) }
        val shimUrl = ensureScheme(_state.value.shimUrl)
        if (shimUrl.isBlank()) {
            _state.update { it.copy(isTestingShim = false, shimOk = false) }
            return@launch
        }
        runCatching {
            val url = shimUrl.trimEnd('/') + "/"
            android.util.Log.d("JellyJar", "Testing Press at: $url")
            val retrofit = retrofit2.Retrofit.Builder()
                .baseUrl(url)
                .client(okHttpClient)
                .addConverterFactory(retrofit2.converter.gson.GsonConverterFactory.create())
                .build()
            retrofit.create(com.fuzzymistborn.jellyjar.api.ShimApiService::class.java).health()
        }
            .onSuccess { health ->
                _state.update { it.copy(isTestingShim = false, shimOk = true, shimVersion = health["version"]) }
            }
            .onFailure { e ->
                android.util.Log.e("JellyJar", "Press test failed: ${e.message}")
                _state.update { it.copy(isTestingShim = false, shimOk = false, shimVersion = null) }
            }
    }

    fun discoverJellyfinServers() = viewModelScope.launch {
        _state.update { it.copy(isDiscovering = true, discoveredServers = emptyList(), discoverError = null) }
        runCatching { discoveryService.discover() }
            .onSuccess { servers ->
                _state.update {
                    it.copy(
                        isDiscovering = false,
                        discoveredServers = servers,
                        discoverError = if (servers.isEmpty()) "No servers found on the local network" else null,
                    )
                }
                if (servers.size == 1) selectDiscoveredServer(servers.first())
            }
            .onFailure { e ->
                _state.update { it.copy(isDiscovering = false, discoverError = e.message ?: "Discovery failed") }
            }
    }

    fun selectDiscoveredServer(server: com.fuzzymistborn.jellyjar.util.DiscoveredJellyfinServer) {
        jellyfinUrlDirty = true
        _state.update { it.copy(jellyfinUrl = server.address, discoveredServers = emptyList()) }
        commitJellyfinUrl()
    }

    fun dismissDiscoveredServers() = _state.update { it.copy(discoveredServers = emptyList(), discoverError = null) }

    private fun ensureScheme(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        // IP addresses default to http (LAN), domain names default to https
        val looksLikeIp = trimmed.split(":")[0].matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        return if (looksLikeIp) "http://$trimmed" else "https://$trimmed"
    }

    fun savePin(pin: String) = viewModelScope.launch {
        if (pin.isBlank()) settings.clearPin()
        else settings.setPin(pin)
    }

    fun clearPin() = viewModelScope.launch { settings.clearPin() }

    fun verifyPin(input: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        val s = settings.settings.first()
        val ok = if (!s.isPinEnabled) true else settings.verifyPin(input, s.parentalPinHash)
        if (ok) settings.markAdminUnlocked()
        onResult(ok)
    }

    fun isAdminGraceActive() = settings.isAdminGraceActive(_state.value.adminPinGraceMinutes)

    fun setAdminPinGraceMinutes(v: Int) {
        _state.update { it.copy(adminPinGraceMinutes = v) }
        viewModelScope.launch { settings.saveAdminPinGraceMinutes(v) }
    }

    // Called when leaving Admin so the grace window counts from the last time it was in use.
    fun markAdminUnlocked() = settings.markAdminUnlocked()

    fun setWifiOnly(v: Boolean) {
        _state.update { it.copy(wifiOnly = v) }
        viewModelScope.launch { settings.saveWifiOnly(v) }
    }

    fun setStreamOverCellular(v: Boolean) {
        _state.update { it.copy(streamOverCellular = v) }
        viewModelScope.launch { settings.saveStreamOverCellular(v) }
    }

    fun setShowContinueWatching(v: Boolean) {
        _state.update { it.copy(showContinueWatching = v) }
        viewModelScope.launch { settings.saveShowContinueWatching(v) }
    }

    fun setShowRecentlyAdded(v: Boolean) {
        _state.update { it.copy(showRecentlyAdded = v) }
        viewModelScope.launch { settings.saveShowRecentlyAdded(v) }
    }

    fun setShowMyList(v: Boolean) {
        _state.update { it.copy(showMyList = v) }
        viewModelScope.launch { settings.saveShowMyList(v) }
    }

    fun setAutoPlayNextEpisode(v: Boolean) {
        _state.update { it.copy(autoPlayNextEpisode = v) }
        viewModelScope.launch { settings.saveAutoPlayNextEpisode(v) }
    }

    fun setPlaybackGesturesEnabled(v: Boolean) {
        _state.update { it.copy(playbackGesturesEnabled = v) }
        viewModelScope.launch { settings.savePlaybackGesturesEnabled(v) }
    }

    fun setIntroSkipEnabled(v: Boolean) {
        _state.update { it.copy(introSkipEnabled = v) }
        viewModelScope.launch { settings.saveIntroSkipEnabled(v) }
    }

    fun setTrickplayEnabled(v: Boolean) {
        _state.update { it.copy(trickplayEnabled = v) }
        viewModelScope.launch { settings.saveTrickplayEnabled(v) }
    }

    fun setPlaybackStatsEnabled(v: Boolean) {
        _state.update { it.copy(playbackStatsEnabled = v) }
        viewModelScope.launch { settings.savePlaybackStatsEnabled(v) }
    }

    fun setGenreFilterEnabled(v: Boolean) {
        _state.update { it.copy(genreFilterEnabled = v) }
        viewModelScope.launch { settings.saveGenreFilterEnabled(v) }
    }

    // Enabling also applies the Kid Mode preset (see SettingsRepository.setKidMode), so the local
    // update only covers the flag — the rest arrives via the settings collector as one emission.
    fun setKidMode(v: Boolean) {
        _state.update { it.copy(kidModeEnabled = v) }
        viewModelScope.launch { settings.setKidMode(v) }
    }

    fun setEpisodeStreakLimit(v: Int) {
        _state.update { it.copy(episodeStreakLimit = v) }
        viewModelScope.launch { settings.saveEpisodeStreakLimit(v) }
    }

    fun setDailyLimitMinutes(v: Int) {
        _state.update { it.copy(dailyLimitMinutes = v) }
        viewModelScope.launch { settings.saveDailyLimitMinutes(v) }
    }

    fun resetScreenTimeToday() = viewModelScope.launch { screenTime.resetToday() }

    fun setForceOfflineMode(v: Boolean) {
        _state.update { it.copy(forceOfflineMode = v) }
        viewModelScope.launch { settings.saveForceOfflineMode(v) }
    }

    fun setMaxConcurrentDownloads(v: Int) {
        _state.update { it.copy(maxConcurrentDownloads = v) }
        viewModelScope.launch { settings.saveMaxConcurrentDownloads(v) }
    }

    fun setPlaybackQuality(v: com.fuzzymistborn.jellyjar.model.PlaybackQuality) {
        _state.update { it.copy(playbackQuality = v) }
        viewModelScope.launch { settings.savePlaybackQuality(v) }
    }

    private suspend fun refreshStorageInfo() {
        val (info, folders) = downloadRepo.getStorageSnapshot()
        _state.update {
            it.copy(
                folderStorage = folders,
                storageInfo = if (info.totalBytes > 0) formatStorageInfo(info) else null,
            )
        }
    }

    private fun formatStorageInfo(info: com.fuzzymistborn.jellyjar.data.repository.DeviceStorageInfo): String {
        fun gb(bytes: Long) = "%.1f GB".format(bytes / 1_073_741_824.0)
        return "${gb(info.usedByJellyJarBytes)} used by JellyJar · ${gb(info.freeBytes)} free of ${gb(info.totalBytes)}"
    }
}

// ─── Downloads Queue ViewModel ────────────────────────────────────────────────

data class DownloadsState(
    val active: List<com.fuzzymistborn.jellyjar.data.local.DownloadEntity> = emptyList(),
    val queued: List<com.fuzzymistborn.jellyjar.data.local.DownloadEntity> = emptyList(),
    val completed: List<com.fuzzymistborn.jellyjar.data.local.DownloadEntity> = emptyList(),
    val failed: List<com.fuzzymistborn.jellyjar.data.local.DownloadEntity> = emptyList(),
    val queuePaused: Boolean = false,
    val jellyfinUrl: String = "",
    val etaByJellyfinId: Map<String, Int?> = emptyMap(),
    val downloadError: String? = null,
    val kidModeEnabled: Boolean = false,
    // Configured download folders (priority order) — the targets of "Move to…".
    val folders: List<com.fuzzymistborn.jellyjar.data.repository.FolderInfo> = emptyList(),
    // Completed downloads whose storage is out right now (SD card ejected).
    val unavailableIds: Set<String> = emptySet(),
    // Folder each completed download lives in, for the "where" label.
    val folderLabelById: Map<String, String> = emptyMap(),
    // Folder URI each completed download lives in (for excluding it from the Move targets).
    val folderRootById: Map<String, String> = emptyMap(),
    val movingIds: Set<String> = emptySet(),
    // How the "Available Offline" list is searched/filtered/sorted, and which series are open.
    val browse: DownloadsBrowse = DownloadsBrowse(),
    // Open groups: series/season keys in the offline list, "queue:"/"active:" keys above it.
    val expandedSeries: Set<String> = emptySet(),
    // Device-wide figures for the storage panel, and per-folder usage.
    val deviceFreeBytes: Long = 0L,
    val deviceTotalBytes: Long = 0L,
    val folderStorage: List<com.fuzzymistborn.jellyjar.data.repository.FolderStorage> = emptyList(),
)

private data class DownloadFolderView(
    val infos: List<com.fuzzymistborn.jellyjar.data.repository.FolderInfo>,
    val unavailableIds: Set<String>,
    val labelById: Map<String, String>,
    val rootById: Map<String, String>,
    val freeBytes: Long,
    val totalBytes: Long,
    val folderStorage: List<com.fuzzymistborn.jellyjar.data.repository.FolderStorage>,
)

@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val downloadRepo: DownloadRepository,
    private val settings: SettingsRepository,
    private val storage: com.fuzzymistborn.jellyjar.data.repository.DownloadStorage,
) : ViewModel() {

    private val _state = MutableStateFlow(DownloadsState())
    val state: StateFlow<DownloadsState> = _state.asStateFlow()

    private val progressSamples = mutableMapOf<String, Pair<Float, Long>>()

    init {
        viewModelScope.launch {
            settings.settings.collect { s ->
                _state.update {
                    it.copy(
                        jellyfinUrl = s.jellyfinUrl,
                        queuePaused = s.downloadQueuePaused,
                        kidModeEnabled = s.kidModeEnabled,
                    )
                }
            }
        }
        // Which finished downloads sit on storage that isn't there right now, and where each lives.
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(storage.folderInfos, downloadRepo.completedDownloads) { infos, completed ->
                val uris = infos.map { it.uri }
                val unavailable = infos.filterNot { it.available }.map { it.uri }.toSet()
                val labels = infos.associate { it.uri to it.label }
                val labelById = completed.mapNotNull { d ->
                    storage.rootOf(d, uris)?.let { root -> labels[root]?.let { d.jellyfinId to it } }
                }.toMap()
                val rootById = completed.mapNotNull { d -> storage.rootOf(d, uris)?.let { d.jellyfinId to it } }.toMap()
                val (device, perFolder) = downloadRepo.getStorageSnapshot()
                DownloadFolderView(
                    infos,
                    completed.filter { storage.isUnavailable(it, uris, unavailable) }.map { it.jellyfinId }.toSet(),
                    labelById,
                    rootById,
                    device.freeBytes,
                    device.totalBytes,
                    perFolder,
                )
            }.collect { v ->
                _state.update {
                    it.copy(
                        folders = v.infos, unavailableIds = v.unavailableIds,
                        folderLabelById = v.labelById, folderRootById = v.rootById,
                        deviceFreeBytes = v.freeBytes, deviceTotalBytes = v.totalBytes,
                        folderStorage = v.folderStorage,
                    )
                }
            }
        }
        viewModelScope.launch {
            downloadRepo.movingIds.collect { ids -> _state.update { it.copy(movingIds = ids) } }
        }
        viewModelScope.launch {
            downloadRepo.moveErrors.collect { msg -> _state.update { it.copy(downloadError = msg) } }
        }
        viewModelScope.launch {
            downloadRepo.downloads.collect { all ->
                val now = System.currentTimeMillis()
                val activeStatusNames = listOf(
                    com.fuzzymistborn.jellyjar.model.DownloadStatus.TRANSCODING.name,
                    com.fuzzymistborn.jellyjar.model.DownloadStatus.DOWNLOADING.name,
                )
                val newEtas = mutableMapOf<String, Int?>()
                all.filter { d -> d.status in activeStatusNames }.forEach { d ->
                    val prev = progressSamples[d.jellyfinId]
                    if (prev != null && d.progress > prev.first && d.progress < 100f) {
                        val elapsedMs = now - prev.second
                        val eta = if (elapsedMs > 0) {
                            val rate = (d.progress - prev.first) / elapsedMs.toFloat()
                            ((100f - d.progress) / rate / 60000f).toInt().coerceAtLeast(1)
                        } else {
                            _state.value.etaByJellyfinId[d.jellyfinId]
                        }
                        newEtas[d.jellyfinId] = eta
                        progressSamples[d.jellyfinId] = d.progress to now
                    } else if (prev == null || d.progress < prev.first) {
                        // No sample yet, or progress went backwards (e.g. a retry restarted this
                        // item from 0) — a stale baseline from a previous attempt would otherwise
                        // pin the ETA to null/wrong until progress climbs back past the old value.
                        newEtas[d.jellyfinId] = null
                        progressSamples[d.jellyfinId] = d.progress to now
                    } else {
                        // This item's progress hasn't advanced since the last emission of the shared
                        // downloads Flow (likely triggered by a different concurrent download ticking).
                        // Keep the last known ETA and baseline instead of resetting — otherwise ETA
                        // flickers/disappears whenever 2+ downloads are active at once.
                        newEtas[d.jellyfinId] = _state.value.etaByJellyfinId[d.jellyfinId]
                    }
                }
                // newEtas holds exactly the currently-active ids; anything else in the sample map
                // has completed or failed and would otherwise be kept for the ViewModel's lifetime.
                progressSamples.keys.retainAll(newEtas.keys)

                val completed = all.filter { d -> d.status == com.fuzzymistborn.jellyjar.model.DownloadStatus.COMPLETE.name }

                _state.update {
                    it.copy(
                        active = all.filter { d -> d.status in activeStatusNames },
                        queued = all
                            .filter { d -> d.status == com.fuzzymistborn.jellyjar.model.DownloadStatus.QUEUED.name }
                            .sortedWith(compareBy({ d -> d.queuePosition }, { d -> d.addedAt })),
                        completed = completed,
                        failed = all.filter { d -> d.status == com.fuzzymistborn.jellyjar.model.DownloadStatus.FAILED.name },
                        etaByJellyfinId = newEtas,
                    )
                }
            }
        }
    }

    fun moveDownload(jellyfinId: String, targetFolder: String) =
        downloadRepo.startMove(jellyfinId, targetFolder)

    // Deletes (or cancels) a batch of downloads — a series, a season, or whatever a filter shows.
    fun deleteDownloads(ids: Collection<String>) = viewModelScope.launch {
        ids.forEach { downloadRepo.deleteDownload(it) }
    }

    // Starts a move for each finished download that isn't already in [folder] or on ejected storage.
    fun moveDownloads(ids: Collection<String>, folder: String) {
        val s = _state.value
        ids.filter { it !in s.unavailableIds && s.folderRootById[it] != folder }
            .forEach { downloadRepo.startMove(it, folder) }
    }

    fun deleteOldest(count: Int) = viewModelScope.launch {
        _state.value.completed.sortedBy { it.addedAt }.take(count).forEach { downloadRepo.deleteDownload(it.jellyfinId) }
    }

    fun setSort(sort: DownloadSort) = _state.update { it.copy(browse = it.browse.copy(sort = sort)) }
    fun setFilter(filter: DownloadFilter) = _state.update { it.copy(browse = it.browse.copy(filter = filter)) }
    fun setFolderFilter(folder: String?) = _state.update { it.copy(browse = it.browse.copy(folder = folder)) }
    fun setQuery(query: String) = _state.update { it.copy(browse = it.browse.copy(query = query)) }
    fun clearFilters() = _state.update { it.copy(browse = it.browse.copy(filter = DownloadFilter.ALL, folder = null, query = "")) }
    fun toggleSeries(key: String) = _state.update {
        it.copy(expandedSeries = if (key in it.expandedSeries) it.expandedSeries - key else it.expandedSeries + key)
    }

    fun cancelDownload(jellyfinId: String) = viewModelScope.launch {
        downloadRepo.deleteDownload(jellyfinId)
    }

    fun removeDownload(jellyfinId: String) = viewModelScope.launch {
        downloadRepo.deleteDownload(jellyfinId)
    }

    fun retryDownload(jellyfinId: String) = viewModelScope.launch {
        val entity = downloadRepo.findById(jellyfinId) ?: return@launch
        downloadRepo.retryTranscode(entity).onFailure {
            _state.update { s -> s.copy(downloadError = "Couldn't retry download: ${it.message ?: "unknown error"}") }
        }
    }

    fun clearDownloadError() = _state.update { it.copy(downloadError = null) }

    fun pauseQueue() = viewModelScope.launch { settings.saveDownloadQueuePaused(true) }

    fun resumeQueue() = viewModelScope.launch { settings.saveDownloadQueuePaused(false) }

    fun moveUp(jellyfinId: String) = viewModelScope.launch { downloadRepo.moveInQueue(jellyfinId, -1) }

    fun moveDown(jellyfinId: String) = viewModelScope.launch { downloadRepo.moveInQueue(jellyfinId, 1) }

    fun prioritize(jellyfinId: String) = viewModelScope.launch { downloadRepo.prioritize(jellyfinId) }

    fun cancelAllActive() = viewModelScope.launch {
        (_state.value.active + _state.value.queued).forEach { downloadRepo.deleteDownload(it.jellyfinId) }
    }

    fun deleteAllCompleted() = viewModelScope.launch {
        _state.value.completed.forEach { downloadRepo.deleteDownload(it.jellyfinId) }
    }

    fun retryAllFailed() = viewModelScope.launch {
        var failCount = 0
        _state.value.failed.forEach { downloadRepo.retryTranscode(it).onFailure { failCount++ } }
        if (failCount > 0) _state.update { it.copy(downloadError = "$failCount download(s) failed to retry") }
    }

    fun clearAllFailed() = viewModelScope.launch {
        _state.value.failed.forEach { downloadRepo.deleteDownload(it.jellyfinId) }
    }

    fun thumbnailUrl(jellyfinId: String): String =
        com.fuzzymistborn.jellyjar.api.JellyfinImageHelper.primaryImageUrl(
            _state.value.jellyfinUrl, jellyfinId, maxWidth = 200
        )
}

// ─── Seasons ViewModel ────────────────────────────────────────────────────────

// ─── Season ViewModel ─────────────────────────────────────────────────────────

data class SeasonState(
    val seasonId: String? = null,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonName: String? = null,
    val episodes: List<JellyfinItem> = emptyList(),
    val episodeDownloads: Map<String, DownloadEntity> = emptyMap(),
    val isLoading: Boolean = false,
    val isOnline: Boolean = true,
    val isWifi: Boolean = true,
    val streamOverCellular: Boolean = false,
    val episodeViewGrid: Boolean = false,
    val error: String? = null,
    val downloadError: String? = null,
    val jellyfinUrl: String = "",
    val jellyfinToken: String = "",
    val kidModeEnabled: Boolean = false,
    // Download folders and the last-used one, for the dialog's "Save to" choice and the season's
    // "Move downloads to…" targets.
    val downloadFolders: List<com.fuzzymistborn.jellyjar.data.repository.FolderInfo> = emptyList(),
    val lastDownloadFolder: String? = null,
    // Folder URI each completed download lives in, and those whose storage is out right now.
    val folderRootById: Map<String, String> = emptyMap(),
    val unavailableIds: Set<String> = emptySet(),
    val movingIds: Set<String> = emptySet(),
) {
    val canStream: Boolean get() = isOnline && (isWifi || streamOverCellular)
}

@HiltViewModel
class SeasonViewModel @Inject constructor(
    private val jellyfinRepo: JellyfinRepository,
    private val downloadRepo: DownloadRepository,
    private val settings: SettingsRepository,
    private val networkMonitor: NetworkMonitor,
    private val storage: com.fuzzymistborn.jellyjar.data.repository.DownloadStorage,
) : ViewModel() {

    private val _state = MutableStateFlow(SeasonState())
    val state: StateFlow<SeasonState> = _state.asStateFlow()
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            storage.folderInfos.collect { infos -> _state.update { it.copy(downloadFolders = infos) } }
        }
        viewModelScope.launch {
            settings.settings.map { it.lastDownloadFolder }.distinctUntilChanged().collect { folder ->
                _state.update { it.copy(lastDownloadFolder = folder) }
            }
        }
        viewModelScope.launch {
            combine(
                networkMonitor.isOnline,
                networkMonitor.serverReachable,
                networkMonitor.isWifi,
                settings.settings.map { it.streamOverCellular },
            ) { online, reachable, wifi, overCellular -> Triple(online && reachable, wifi, overCellular) }
                // "Online" here gates Download/Stream: a device on Wi-Fi with the Jellyfin server
                // down can't do either, so don't offer them.
                .collect { (online, wifi, overCellular) ->
                    _state.update { it.copy(isOnline = online, isWifi = wifi, streamOverCellular = overCellular) }
                }
        }
        viewModelScope.launch {
            settings.settings.map { it.kidModeEnabled }.distinctUntilChanged().collect { kidMode ->
                _state.update { it.copy(kidModeEnabled = kidMode) }
            }
        }
        viewModelScope.launch {
            networkMonitor.reconnected.collect {
                val seasonId = _state.value.seasonId
                val seriesId = _state.value.seriesId
                if (seasonId != null && seriesId != null) load(seasonId, seriesId)
            }
        }
        viewModelScope.launch {
            downloadRepo.downloads.collect { all ->
                _state.update { it.copy(episodeDownloads = all.associateBy { d -> d.jellyfinId }) }
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(storage.folderInfos, downloadRepo.completedDownloads) { infos, completed ->
                val uris = infos.map { it.uri }
                val gone = infos.filterNot { it.available }.map { it.uri }.toSet()
                completed.mapNotNull { d -> storage.rootOf(d, uris)?.let { d.jellyfinId to it } }.toMap() to
                    completed.filter { storage.isUnavailable(it, uris, gone) }.map { it.jellyfinId }.toSet()
            }.collect { (roots, unavailable) ->
                _state.update { it.copy(folderRootById = roots, unavailableIds = unavailable) }
            }
        }
        viewModelScope.launch {
            downloadRepo.movingIds.collect { ids -> _state.update { it.copy(movingIds = ids) } }
        }
        viewModelScope.launch {
            downloadRepo.moveErrors.collect { msg -> _state.update { it.copy(downloadError = msg) } }
        }
    }

    // Finished downloads of this season's episodes.
    private fun completedEpisodeIds(): List<String> {
        val downloads = _state.value.episodeDownloads
        return _state.value.episodes.map { it.id }
            .filter { downloads[it]?.status == DownloadStatus.COMPLETE.name }
    }

    fun moveSeasonDownloads(targetFolder: String) {
        val s = _state.value
        completedEpisodeIds()
            .filter { it !in s.unavailableIds && s.folderRootById[it] != targetFolder }
            .forEach { downloadRepo.startMove(it, targetFolder) }
    }

    fun deleteSeasonDownloads() = viewModelScope.launch {
        completedEpisodeIds().forEach { downloadRepo.deleteDownload(it) }
    }

    fun load(seasonId: String, seriesId: String) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
        _state.update { it.copy(isLoading = true, seasonId = seasonId, seriesId = seriesId) }
        val s = settings.settings.first()
        _state.update { it.copy(jellyfinUrl = s.jellyfinUrl, jellyfinToken = s.jellyfinToken, episodeViewGrid = s.episodeViewGrid) }

        // DetailViewModel.loadOfflineSeasons can hand navigation a synthetic
        // "offline-season-$seriesName-$num" id (paired with a synthetic "offline-series-$seriesName"
        // seriesId) when there's no cached Season/Series row backing a downloaded episode. Those ids
        // were never persisted to cached_items, so getCachedItem always misses them — derive
        // seriesName/seasonNumber straight from the ids instead of depending on that lookup. The
        // number is always the last '-'-delimited token, so substringAfterLast is unambiguous even
        // though seriesName itself may contain hyphens.
        val syntheticSeriesName = seriesId.removePrefix("offline-series-").takeIf { seriesId.startsWith("offline-series-") }
        val syntheticSeasonNumber = seasonId.takeIf { it.startsWith("offline-season-") }
            ?.substringAfterLast('-')?.toIntOrNull()

        val cachedSeason = jellyfinRepo.getCachedItem(seasonId)
        val cachedSeries = jellyfinRepo.getCachedItem(seriesId)
        // cachedSeason.seriesName depends on a Season row's own seriesName column, which is not
        // reliably populated (see loadOfflineSeasons) — prefer the series' own name/synthetic name.
        val resolvedSeriesName = cachedSeries?.name ?: syntheticSeriesName ?: cachedSeason?.seriesName
        val resolvedSeasonNumber = cachedSeason?.indexNumber ?: syntheticSeasonNumber

        // Shared by the offline-gated path and the live-call-failure fallback below, so the two
        // can't drift out of sync with each other.
        suspend fun loadOfflineEpisodes() {
            val episodes = if (resolvedSeriesName != null && resolvedSeasonNumber != null) {
                jellyfinRepo.getCachedEpisodesBySeriesAndSeason(resolvedSeriesName, resolvedSeasonNumber)
            } else {
                _state.update { it.copy(error = "Unavailable offline") }
                emptyList()
            }
            _state.update { it.copy(episodes = episodes, isLoading = false) }
        }

        // Offline (or force-offline) must skip the live calls entirely rather than only falling
        // back on failure — a reachable Jellyfin server would otherwise be attempted first even
        // when genuinely offline, and a synthetic id would 404 anyway.
        if (!networkMonitor.isOnline.value) {
            val offlineSeasonName = cachedSeason?.name ?: resolvedSeasonNumber?.let { num -> "Season $num" }
            _state.update { it.copy(seasonName = offlineSeasonName, seriesName = resolvedSeriesName) }
            loadOfflineEpisodes()
            return@launch
        }

        jellyfinRepo.getItem(seasonId)
            .onSuccess { season ->
                _state.update { it.copy(seasonName = season.name, seriesName = season.seriesName) }
            }
            .onFailure {
                if (cachedSeason != null || resolvedSeriesName != null) {
                    _state.update { it.copy(seasonName = cachedSeason?.name ?: it.seasonName, seriesName = resolvedSeriesName ?: it.seriesName) }
                }
            }

        // Load episodes
        jellyfinRepo.getItems(parentId = seasonId, types = "Episode")
            .onSuccess { response ->
                _state.update { it.copy(episodes = response.Items, isLoading = false) }
            }
            .onFailure { loadOfflineEpisodes() }
        }
    }

    // Remembers the dialog's "Save to" choice as the next default. Only when the dialog actually
    // offered one (more than one folder), so a single-folder setup never overwrites it.
    private fun rememberFolder(folder: String?) {
        if (_state.value.downloadFolders.size > 1) viewModelScope.launch { settings.saveLastDownloadFolder(folder) }
    }

    fun queueEpisodeDownload(episode: JellyfinItem, preset: String, targetFolder: String? = null) = viewModelScope.launch {
        rememberFolder(targetFolder)
        val path = episode.mediaSources.richestAudioSource()?.path ?: return@launch
        downloadRepo.queueTranscode(episode, preset, path, targetFolder).onFailure {
            _state.update { s -> s.copy(downloadError = "Couldn't start download: ${it.message ?: "unknown error"}") }
        }
    }

    fun deleteDownload(itemId: String) = viewModelScope.launch {
        downloadRepo.deleteDownload(itemId)
    }

    fun retryEpisodeDownload(itemId: String) = viewModelScope.launch {
        val entity = downloadRepo.findById(itemId) ?: return@launch
        downloadRepo.retryTranscode(entity).onFailure {
            _state.update { s -> s.copy(downloadError = "Couldn't retry download: ${it.message ?: "unknown error"}") }
        }
    }

    fun clearDownloadError() = _state.update { it.copy(downloadError = null) }

    // Which episodes a bulk action covers: "remaining" (everything not downloaded), or "next5" /
    // "next10" counting from [fromEpisodeId] — the season's "next up", the one its Play button
    // offers. They used to count from E01, so on a half-watched season "Next 5" fetched episodes
    // already watched instead of the ones coming up.
    fun bulkEpisodes(kind: String, fromEpisodeId: String?): List<JellyfinItem> {
        val downloads = _state.value.episodeDownloads
        val episodes = _state.value.episodes
        fun wanted(ep: JellyfinItem): Boolean {
            val dl = downloads[ep.id]
            return dl == null || dl.status == DownloadStatus.FAILED.name
        }
        return when (kind) {
            "remaining" -> episodes.filter(::wanted)
            else -> {
                val n = if (kind == "next5") 5 else 10
                val start = episodes.indexOfFirst { it.id == fromEpisodeId }.coerceAtLeast(0)
                episodes.drop(start).filter(::wanted).take(n)
            }
        }
    }

    fun downloadEpisodes(episodes: List<JellyfinItem>, preset: String, targetFolder: String? = null) = viewModelScope.launch {
        rememberFolder(targetFolder)
        val result = downloadRepo.queueEpisodes(episodes, preset, targetFolder)
        result.errorMessage()?.let { msg -> _state.update { it.copy(downloadError = msg) } }
    }

    fun toggleEpisodeView() = viewModelScope.launch {
        val newValue = !_state.value.episodeViewGrid
        _state.update { it.copy(episodeViewGrid = newValue) }
        settings.saveEpisodeViewGrid(newValue)
    }

    // Blank for a synthetic "offline-series-…" id — it would only 404.
    fun backdropUrl() =
        _state.value.seriesId?.takeUnless { it.startsWith("offline-series-") }?.let {
            JellyfinImageHelper.backdropImageUrl(_state.value.jellyfinUrl, it)
        } ?: ""

    fun posterUrl(itemId: String) =
        JellyfinImageHelper.primaryImageUrl(_state.value.jellyfinUrl, itemId)

    // Which item's Primary image represents this season: the season itself, or for a synthetic
    // offline season (DetailViewModel.loadOfflineSeasons) the series — unless that's synthetic
    // too, in which case there's nothing fetchable.
    fun posterItemId(seasonId: String, seriesId: String): String? = when {
        !seasonId.startsWith("offline-season-") -> seasonId
        !seriesId.startsWith("offline-series-") -> seriesId
        else -> null
    }

    fun thumbnailUrl(itemId: String) =
        JellyfinImageHelper.primaryImageUrl(_state.value.jellyfinUrl, itemId, maxWidth = 500)

    suspend fun streamUrl(itemId: String) = jellyfinRepo.getStreamUrl(itemId)
}

// ─── Player ViewModel ─────────────────────────────────────────────────────────

sealed class NextEpisodeTarget {
    abstract val title: String

    data class Local(
        val localPath: String,
        val jellyfinId: String,
        override val title: String = "",
    ) : NextEpisodeTarget()

    data class Stream(
        val streamUrl: String,
        val jellyfinId: String,
        override val title: String = "",
    ) : NextEpisodeTarget()
}

// Everything the player needs to render trickplay scrub previews for one item
data class TrickplaySpec(
    val itemId: String,
    val widthKey: Int,           // resolution key used in the tile URL
    val info: TrickplayInfo,
    val baseUrl: String,
    val token: String,
    val deviceId: String,
)

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val downloadRepo: DownloadRepository,
    private val jellyfinRepo: JellyfinRepository,
    private val playbackSync: com.fuzzymistborn.jellyjar.data.repository.PlaybackSyncRepository,
    private val screenTime: com.fuzzymistborn.jellyjar.data.repository.ScreenTimeManager,
    private val settings: SettingsRepository,
    private val okHttpClient: okhttp3.OkHttpClient,
    private val networkMonitor: NetworkMonitor,
) : ViewModel() {

    suspend fun storageUnavailableReason(jellyfinId: String): String? =
        downloadRepo.storageUnavailableReason(jellyfinId)

    // Lets the player retry a dropped stream on its own once the device is back online.
    val isOnline: StateFlow<Boolean> get() = networkMonitor.isOnline

    // Detached scope for reportStopped(): deliberately NOT tied to viewModelScope/onCleared —
    // it must outlive ViewModel clearing so the final "stopped" event still reaches Jellyfin
    // when the report is triggered by the ViewModel being torn down (e.g. navigating away).
    // Held as a single instance (not recreated per call) so calls share one SupervisorJob
    // instead of each leaking its own untracked scope, and given a handler so a failed report
    // can't crash the process.
    private val detachedScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                android.util.Log.e("PlayerViewModel", "detached report failed", e)
            }
    )

    suspend fun loadStartPosition(jellyfinId: String): Long =
        downloadRepo.getPlaybackPosition(jellyfinId)

    // Only meaningful for streamed playback (downloaded files always play back directly from
    // disk, no negotiation involved) — callers should skip this for local paths. Prefers the
    // diagnostics captured when the stream URL was resolved for this same playback (before
    // navigating here) — PlaybackInfo negotiation is stateful server-side, so a second call can
    // legitimately return a different method than the one actually playing.
    suspend fun loadPlaybackDiagnostics(jellyfinId: String): PlaybackDiagnostics? {
        if (!settings.currentSnapshot().playbackStatsEnabled) return null
        return jellyfinRepo.takeCachedDiagnostics(jellyfinId)
            ?: jellyfinRepo.getStreamUrlWithDiagnostics(jellyfinId).second
    }

    // The server's full track list for the stream currently playing. ExoPlayer's own track list
    // is only equal to this when the file direct-plays: a transcode delivers one audio track and
    // no embedded subtitles, so the picker has to be built from the negotiation instead.
    suspend fun loadStreamResolution(jellyfinId: String): com.fuzzymistborn.jellyjar.data.repository.StreamResolution? =
        jellyfinRepo.takeCachedResolution(jellyfinId)
            ?: runCatching { jellyfinRepo.resolveStream(jellyfinId) }.getOrNull()

    // Re-negotiates the same playback with different server-side track selections. Needed for
    // audio on a transcoded stream, and for image subtitles (which can only be burned in).
    suspend fun changeStreamTracks(
        jellyfinId: String,
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?,
    ): com.fuzzymistborn.jellyjar.data.repository.StreamResolution =
        jellyfinRepo.resolveStream(
            jellyfinId,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )

    // Re-negotiates the stream at a different quality mid-playback (in-player quality switcher).
    // Session-only — deliberately doesn't touch the persisted Admin default, so switching for one
    // title doesn't silently change what every other title streams at.
    suspend fun changeStreamQuality(
        jellyfinId: String,
        quality: com.fuzzymistborn.jellyjar.model.PlaybackQuality,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
    ): com.fuzzymistborn.jellyjar.data.repository.StreamResolution =
        jellyfinRepo.resolveStream(jellyfinId, quality, audioStreamIndex, subtitleStreamIndex)

    suspend fun currentPlaybackQuality(): com.fuzzymistborn.jellyjar.model.PlaybackQuality =
        settings.currentSnapshot().playbackQuality

    // Intro/credits markers for the skip button. Prefers segments captured on the download
    // (works offline), falls back to asking the server. Empty when the setting is off.
    suspend fun loadSkipSegments(jellyfinId: String): List<SkipSegment> {
        if (!settings.currentSnapshot().introSkipEnabled) return emptyList()
        downloadRepo.findById(jellyfinId)?.segmentsJson?.let { json ->
            runCatching {
                com.google.gson.Gson().fromJson(json, Array<SkipSegment>::class.java).toList()
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return runCatching { jellyfinRepo.getSkipSegments(jellyfinId) }.getOrDefault(emptyList())
    }

    // Track flags Press recorded for a downloaded file (see OutputTracks). Null for streams,
    // downloads made before Press reported them, or unparseable JSON.
    suspend fun loadOfflineTracks(jellyfinId: String): com.fuzzymistborn.jellyjar.model.OutputTracks? =
        downloadRepo.findById(jellyfinId)?.tracksJson?.let { json ->
            runCatching {
                com.google.gson.Gson().fromJson(json, com.fuzzymistborn.jellyjar.model.OutputTracks::class.java)
            }.getOrNull()
        }

    // Trickplay tile metadata for scrub previews. Server-generated tiles only, so this is
    // stream-playback + online only; returns null when disabled or unavailable.
    suspend fun loadTrickplay(jellyfinId: String): TrickplaySpec? {
        val s = settings.currentSnapshot()
        if (!s.trickplayEnabled || s.jellyfinUrl.isBlank()) return null
        val item = jellyfinRepo.getItem(jellyfinId).getOrNull() ?: return null
        val byWidth = item.trickplay?.values?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        // Pick the resolution closest to 320px — big enough to read, small to fetch
        val entry = byWidth.entries.minByOrNull {
            kotlin.math.abs((it.key.toIntOrNull() ?: it.value.width) - 320)
        } ?: return null
        return TrickplaySpec(
            itemId = item.id,
            widthKey = entry.key.toIntOrNull() ?: entry.value.width,
            info = entry.value,
            baseUrl = s.jellyfinUrl,
            token = s.jellyfinToken,
            deviceId = s.jellyfinDeviceId,
        )
    }

    private val tileCache = android.util.LruCache<String, android.graphics.Bitmap>(6)

    // Fetches and decodes one trickplay tile (a grid of thumbnails); cached per URL.
    suspend fun loadTrickplayTile(spec: TrickplaySpec, tileIndex: Int): android.graphics.Bitmap? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val url = JellyfinImageHelper.trickplayTileUrl(spec.baseUrl, spec.itemId, spec.widthKey, tileIndex)
            tileCache.get(url)?.let { return@withContext it }
            runCatching {
                val request = okhttp3.Request.Builder()
                    .url(url)
                    .header("Authorization", JellyfinImageHelper.authHeader(spec.token, spec.deviceId))
                    .build()
                val response = okHttpClient.newCall(request).execute()
                response.use {
                    if (!it.isSuccessful) return@runCatching null
                    android.graphics.BitmapFactory.decodeStream(it.body.byteStream())
                }
            }.getOrNull()?.also { tileCache.put(url, it) }
        }

    // Resolves the episode that should play next when `currentJellyfinId` finishes, honoring the
    // Auto-play Next Episode setting. Tries the live Jellyfin server first, then falls back to the
    // offline cache (only episodes with a completed local download can be targeted while offline).
    suspend fun resolveNextEpisode(currentJellyfinId: String): NextEpisodeTarget? {
        if (!settings.currentSnapshot().autoPlayNextEpisode) return null

        // If the server is reachable, trust its answer outright — including "no next episode"
        // (series finale) — rather than falling through to a possibly-stale offline cache.
        val onlineCurrent = jellyfinRepo.getItem(currentJellyfinId).getOrNull()
        if (onlineCurrent != null) {
            val next = jellyfinRepo.findNextEpisodeOnline(onlineCurrent) ?: return null
            val dl = downloadRepo.findById(next.id)
            return if (dl?.status == com.fuzzymistborn.jellyjar.model.DownloadStatus.COMPLETE.name) {
                NextEpisodeTarget.Local(dl.playbackUri(), next.id, nextEpisodeLabel(next.name, next.parentIndexNumber, next.indexNumber))
            } else {
                NextEpisodeTarget.Stream(
                    jellyfinRepo.getStreamUrl(next.id),
                    next.id,
                    nextEpisodeLabel(next.name, next.parentIndexNumber, next.indexNumber),
                )
            }
        }

        val cached = jellyfinRepo.getCachedItem(currentJellyfinId) ?: return null
        val seriesName = cached.seriesName ?: return null
        val seasonNumber = cached.parentIndexNumber ?: return null
        if (cached.type != "Episode") return null

        val inSeason = jellyfinRepo.getCachedEpisodesBySeriesAndSeason(seriesName, seasonNumber)
            .sortedBy { it.indexNumber ?: Int.MAX_VALUE }
        val next = inSeason.firstOrNull { (it.indexNumber ?: -1) > (cached.indexNumber ?: -1) }
            ?: jellyfinRepo.getCachedSeasonsBySeriesName(seriesName)
                .sortedBy { it.indexNumber ?: Int.MAX_VALUE }
                .firstOrNull { (it.indexNumber ?: -1) > seasonNumber }
                ?.indexNumber
                ?.let { nextSeasonNum ->
                    jellyfinRepo.getCachedEpisodesBySeriesAndSeason(seriesName, nextSeasonNum)
                        .sortedBy { it.indexNumber ?: Int.MAX_VALUE }
                        .firstOrNull()
                }
            ?: return null

        val dl = downloadRepo.findById(next.id)
        return if (dl?.status == com.fuzzymistborn.jellyjar.model.DownloadStatus.COMPLETE.name) {
            NextEpisodeTarget.Local(
                dl.playbackUri(),
                next.id,
                nextEpisodeLabel(next.name, next.parentIndexNumber, next.indexNumber),
            )
        } else null
    }

    // "S02E04 · Episode Name" when the numbering is known, bare name otherwise.
    private fun nextEpisodeLabel(name: String?, season: Int?, episode: Int?): String {
        val title = name.orEmpty()
        if (season == null || episode == null) return title
        val code = "S%02dE%02d".format(season, episode)
        return if (title.isBlank()) code else "$code · $title"
    }

    suspend fun autoPlayEnabled(): Boolean = settings.currentSnapshot().autoPlayNextEpisode

    suspend fun gesturesEnabled(): Boolean = settings.currentSnapshot().playbackGesturesEnabled

    // ── Kid Mode screen-time limits (all no-ops while Kid Mode is off) ─────────
    fun onPlayerStart(autoAdvanced: Boolean) = screenTime.onPlayerStart(autoAdvanced)
    suspend fun streakReached(): Boolean = screenTime.streakReached()
    suspend fun dailyLimitReached(): Boolean = screenTime.dailyLimitReached()
    suspend fun remainingScreenTimeMs(): Long? = screenTime.remainingMs()

    // Detached like reportStopped(): the final partial interval is flushed from the player's
    // onDispose, after this ViewModel may already be clearing.
    fun addWatched(ms: Long) {
        detachedScope.launch { screenTime.addWatched(ms) }
    }

    // A grown-up override needs a PIN; without one the limits have no way to be lifted in-player
    // (the Admin card nags to set one).
    suspend fun canOverrideLimits(): Boolean = settings.currentSnapshot().isPinEnabled

    suspend fun verifyPin(pin: String): Boolean {
        val s = settings.currentSnapshot()
        return s.isPinEnabled && settings.verifyPin(pin, s.parentalPinHash)
    }

    suspend fun grantMinutes(minutes: Int) = screenTime.grantMinutes(minutes)
    fun grantEpisode() = screenTime.grantEpisode()
    suspend fun grantUnlimitedToday() = screenTime.grantUnlimitedToday()

    fun savePosition(jellyfinId: String, positionMs: Long) = viewModelScope.launch {
        downloadRepo.updatePlaybackPosition(jellyfinId, positionMs)
    }

    fun reportStart(jellyfinId: String, positionMs: Long, mediaSourceId: String? = null) = viewModelScope.launch {
        jellyfinRepo.reportPlaybackStart(jellyfinId, positionMs, mediaSourceId)
    }

    fun reportProgress(jellyfinId: String, positionMs: Long, isPaused: Boolean, mediaSourceId: String? = null) = viewModelScope.launch {
        // Progress reports are the only Jellyfin traffic during a long stream, so they're also the
        // earliest sign the server went away (home shows its banner) or came back (home reloads).
        jellyfinRepo.reportPlaybackProgress(jellyfinId, positionMs, isPaused, mediaSourceId)
            .onSuccess { networkMonitor.reportServerReachable(true) }
            .onFailure { networkMonitor.reportServerFailure(it) }
    }

    // Goes through PlaybackSyncRepository rather than straight to Jellyfin, so a stop that can't
    // reach the server (offline download, LAN out of range) is queued and synced later instead of
    // silently dropped.
    fun reportStopped(jellyfinId: String, positionMs: Long, mediaSourceId: String? = null) {
        detachedScope.launch {
            playbackSync.recordStopped(jellyfinId, positionMs, mediaSourceId)
        }
    }

    // Called instead of reportStopped()/savePosition() when playback actually ran to the end
    // (Player.STATE_ENDED) rather than being merely paused/backed-out mid-way. Reports position 0
    // so the item doesn't linger with a near-100% resume position — the server marks watched items
    // played on its own, but doesn't always zero PlaybackPositionTicks in the same response, and the
    // local download's cached playbackPositionMs never gets touched by the server at all.
    fun markFinished(jellyfinId: String, mediaSourceId: String? = null) {
        detachedScope.launch {
            downloadRepo.updatePlaybackPosition(jellyfinId, 0L)
            downloadRepo.updatePlayed(jellyfinId, true)
            playbackSync.recordFinished(jellyfinId, mediaSourceId)
        }
    }
}


// ─── Ready on Press ───────────────────────────────────────────────────────────

data class ReadyOnPressRow(val entry: ReadyEntry, val item: JellyfinItem)

data class ReadyOnPressState(
    val isLoading: Boolean = true,
    val error: String? = null,
    val rows: List<ReadyOnPressRow> = emptyList(),
    val jellyfinUrl: String = "",
    // Download status by Jellyfin id, so a row shows "Downloaded"/"In progress" instead of a button
    val downloadStatus: Map<String, String> = emptyMap(),
    val browse: ReadyBrowse = ReadyBrowse(),
    // Free space across the download folders, for the batch-download confirmation.
    val freeBytes: Long = 0L,
    // Series (ReadyGroup.key) the user has opened.
    val expanded: Set<String> = emptySet(),
) {
    // Ids already on the device or on their way; a failed one can be tried again, so it isn't here.
    val downloadedIds: Set<String> get() = downloadStatus.filterValues { it != DownloadStatus.FAILED.name }.keys
}

// Finished files already sitting on Press. Downloading one is the normal queue path: Press hands
// the existing file back (see "Press Output Reuse") instead of encoding.
@HiltViewModel
class ReadyOnPressViewModel @Inject constructor(
    private val jellyfinRepo: JellyfinRepository,
    private val downloadRepo: DownloadRepository,
    private val settings: SettingsRepository,
    private val storage: com.fuzzymistborn.jellyjar.data.repository.DownloadStorage,
) : ViewModel() {

    private val _state = MutableStateFlow(ReadyOnPressState())
    val state: StateFlow<ReadyOnPressState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            settings.settings.collect { s -> _state.update { it.copy(jellyfinUrl = s.jellyfinUrl) } }
        }
        viewModelScope.launch {
            downloadRepo.downloads.collect { all ->
                _state.update { it.copy(downloadStatus = all.associate { d -> d.jellyfinId to d.status }) }
            }
        }
        viewModelScope.launch {
            storage.folderInfos.collect { infos ->
                _state.update { it.copy(freeBytes = com.fuzzymistborn.jellyjar.data.repository.totalFreeBytes(infos)) }
            }
        }
        refresh()
    }

    fun refresh() = viewModelScope.launch {
        _state.update { it.copy(isLoading = true, error = null) }
        val entries = downloadRepo.readyLibrary().getOrElse { e ->
            _state.update { it.copy(isLoading = false, error = "Couldn't reach Press: ${e.message ?: "unknown error"}") }
            return@launch
        }
        // Jellyfin drops ids this account can't see, so rows only appear for titles the signed-in
        // user could download anyway.
        val items = jellyfinRepo.getItemsByIds(entries.map { it.item_id }.distinct()).getOrElse { e ->
            _state.update { it.copy(isLoading = false, error = "Couldn't reach Jellyfin: ${e.message ?: "unknown error"}") }
            return@launch
        }.associateBy { it.id }
        val rows = entries.mapNotNull { e -> items[e.item_id]?.let { ReadyOnPressRow(e, it) } }
        _state.update { it.copy(isLoading = false, rows = rows) }
    }

    fun setSort(sort: DownloadSort) = _state.update { it.copy(browse = it.browse.copy(sort = sort)) }
    fun setFilter(filter: ReadyFilter) = _state.update { it.copy(browse = it.browse.copy(filter = filter)) }
    fun setQuery(query: String) = _state.update { it.copy(browse = it.browse.copy(query = query)) }
    fun clearFilters() = _state.update { it.copy(browse = it.browse.copy(filter = ReadyFilter.ALL, query = "")) }
    fun toggleExpanded(key: String) = _state.update {
        it.copy(expanded = if (key in it.expanded) it.expanded - key else it.expanded + key)
    }

    // Queues every file in [rows] that isn't already on the device or in the queue. Each is asked
    // for with the preset it was encoded at, so Press hands back the existing file.
    fun downloadAll(rows: List<ReadyOnPressRow>) = viewModelScope.launch {
        val have = _state.value.downloadedIds
        val problems = rows.filter { it.item.id !in have }
            .groupBy { it.entry.preset }
            .mapNotNull { (preset, group) ->
                downloadRepo.queueEpisodes(group.map { it.item }, preset).errorMessage()
            }
        if (problems.isNotEmpty()) _state.update { it.copy(error = problems.joinToString(". ")) }
    }

    fun download(row: ReadyOnPressRow) = viewModelScope.launch {
        val path = row.item.mediaSources.richestAudioSource()?.path ?: return@launch
        downloadRepo.queueTranscode(row.item, row.entry.preset, path).onFailure { e ->
            _state.update { it.copy(error = "Couldn't start download: ${e.message ?: "unknown error"}") }
        }
    }
}
