package eu.kanade.tachiyomi.ui.browse.anime.source.browse

import android.content.res.Configuration
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.core.preference.asState
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.anime.interactor.GetExhSavedSearch
import eu.kanade.domain.source.anime.interactor.InsertSavedSearch
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.FilterList
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.util.removeBackgrounds
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import logcat.LogPriority
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.SetAnimeCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.GetDuplicateLibraryAnime
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.toAnimeUpdate
import tachiyomi.domain.items.episode.interactor.SetAnimeDefaultEpisodeFlags
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.interactor.DeleteSavedSearchById
import tachiyomi.domain.source.anime.interactor.GetRemoteAnime
import tachiyomi.domain.source.anime.model.EXHSavedSearch
import tachiyomi.domain.source.anime.model.SavedSearch
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.i18n.tail.TLMR
import xyz.nulldev.ts.api.http.serializer.FilterSerializer
import java.time.Instant
import eu.kanade.tachiyomi.animesource.model.AnimeFilter as AnimeSourceModelFilter

@AssistedInject
class BrowseAnimeSourceViewModel(
    @Assisted private val sourceId: Long,
    @Assisted listingQuery: String?,
    // SY -->
    @Assisted private val filtersJson: String? = null,
    @Assisted private val savedSearch: Long? = null,
    // SY <--
    sourceManager: AnimeSourceManager,
    sourcePreferences: SourcePreferences,
    private val libraryPreferences: LibraryPreferences,
    private val coverCache: AnimeCoverCache,
    private val backgroundCache: AnimeBackgroundCache,
    private val getRemoteAnime: GetRemoteAnime,
    private val getDuplicateAnimelibAnime: GetDuplicateLibraryAnime,
    private val getCategories: GetAnimeCategories,
    private val setAnimeCategories: SetAnimeCategories,
    private val setAnimeDefaultEpisodeFlags: SetAnimeDefaultEpisodeFlags,
    private val getAnime: GetAnime,
    private val networkToLocalAnime: NetworkToLocalAnime,
    private val updateAnime: UpdateAnime,
    private val addTracks: AddAnimeTracks,
    getIncognitoState: GetAnimeIncognitoState,
    // SY -->
    uiPreferences: UiPreferences,
    private val deleteSavedSearchById: DeleteSavedSearchById,
    private val insertSavedSearch: InsertSavedSearch,
    private val getExhSavedSearch: GetExhSavedSearch,
    // SY <--
) : ViewModel() {

    val state: StateFlow<BrowseAnimeSourceViewModel.State>
        field = MutableStateFlow<BrowseAnimeSourceViewModel.State>(
            State(
                listing = Listing.valueOf(listingQuery),
                listingReady = savedSearch == null && filtersJson == null,
            ),
        )

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(
            sourceId: Long,
            listingQuery: String?,
            filtersJson: String? = null,
            savedSearch: Long? = null,
        ): BrowseAnimeSourceViewModel
    }

    var displayMode by sourcePreferences.sourceDisplayMode.asState(viewModelScope)

    var source = sourceManager.getOrStub(sourceId)

    // SY -->
    val startExpanded by uiPreferences.expandFilters.asState(viewModelScope)

    private val filterSerializer = FilterSerializer()
    private var selectSavedSearchJob: Job? = null

    // SY <--
    init {
        // KMK -->
        viewModelScope.launch {
            var retry = 10
            while (source !is AnimeCatalogueSource && retry-- > 0) {
                // Sometime source is late to load, so we need to wait a bit
                delay(100)
                source = sourceManager.getOrStub(sourceId)
            }
            val source = source
            if (source !is AnimeCatalogueSource) {
                state.update { it.copy(listingReady = true) }
                return@launch
            }
            // KMK <--

            prepareInitialListing(source)

            if (!getIncognitoState.await(source.id)) {
                sourcePreferences.lastUsedSource.set(source.id)
            }

            // SY -->
            getExhSavedSearch.subscribe(source.id, source::getFilterList)
                .map { it.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, EXHSavedSearch::name)) }
                .onEach { savedSearches ->
                    state.update { it.copy(savedSearches = savedSearches.toImmutableList()) }
                }
                .launchIn(viewModelScope)
            // SY <--
        }
    }

    private suspend fun prepareInitialListing(source: AnimeCatalogueSource) {
        val stored = savedSearch?.let { getExhSavedSearch.awaitOne(it, source::getFilterList) }
        if (stored != null && selectSavedSearch(stored)) return

        val filters = withIOContext { source.getFilterList() }
        val requestedFilters = filtersJson?.let { json ->
            runCatching { Json.decodeFromString<JsonArray>(json) }.getOrNull()
        }
        if (requestedFilters != null) filterSerializer.deserialize(filters, requestedFilters)

        state.update {
            val query = (it.listing as? Listing.Search)?.query
            val initialListing = if (it.listing is Listing.Search || requestedFilters != null) {
                Listing.Search(query, filters)
            } else {
                it.listing
            }
            it.copy(
                listing = initialListing,
                filters = filters,
                toolbarQuery = query,
                listingReady = true,
            )
        }
    }

    /**
     * Flow of Pager flow tied to [State.listing]
     */
    private val hideInLibraryItems = sourcePreferences.hideInAnimeLibraryItems.get()
    val animePagerFlowFlow = state.map { state -> state.takeIf { it.listingReady }?.listing }
        .filterNotNull()
        .distinctUntilChanged()
        .map { listing ->
            Pager(PagingConfig(pageSize = 25)) {
                getRemoteAnime.subscribe(sourceId, listing.query ?: "", listing.filters)
            }.flow.map { pagingData ->
                pagingData.map {
                    networkToLocalAnime.await(it.toDomainAnime(sourceId))
                        .let { localAnime -> getAnime.subscribe(localAnime.url, localAnime.source) }
                        .filterNotNull()
                        .stateIn(viewModelScope)
                }
                    .filter { !hideInLibraryItems || !it.value.favorite }
            }
                .cachedIn(viewModelScope)
        }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyFlow())

    fun getColumnsPreference(orientation: Int): GridCells {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (isLandscape) {
            libraryPreferences.animeLandscapeColumns
        } else {
            libraryPreferences.animePortraitColumns
        }.get()
        return if (columns == 0) GridCells.Adaptive(128.dp) else GridCells.Fixed(columns)
    }

    // returns the number from the size slider
    fun getColumnsPreferenceForCurrentOrientation(orientation: Int): Int {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (isLandscape) {
            libraryPreferences.animeLandscapeColumns
        } else {
            libraryPreferences.animePortraitColumns
        }.get()
    }

    fun resetFilters() {
        // KMK -->
        val source = source
        // KMK <--
        if (source !is AnimeCatalogueSource) return
        // KMK -->
        setFilters(source.getFilterList())

        reloadSavedSearches()
        // KMK <--
        state.update { it.copy(filters = source.getFilterList()) }
    }

    fun setListing(listing: Listing) {
        selectSavedSearchJob?.cancel()
        state.update { it.copy(listing = listing, toolbarQuery = null) }
    }

    fun setFilters(filters: FilterList) {
        if (source !is AnimeCatalogueSource) return
        state.update {
            it.copy(
                filters = filters,
            )
        }
    }

    fun search(
        query: String? = null,
        filters: FilterList? = null,
    ) {
        // KMK -->
        val source = source
        // KMK <--
        if (source !is AnimeCatalogueSource) return
        selectSavedSearchJob?.cancel()
        state.update {
            val input = it.listing as? Listing.Search
                ?: Listing.Search(query = null, filters = source.getFilterList())
            val searchQuery = query ?: input.query
            it.copy(
                listing = input.copy(
                    query = searchQuery,
                    filters = filters ?: input.filters,
                    savedSearchId = null,
                ),
                filters = filters ?: it.filters,
                toolbarQuery = searchQuery,
            )
        }
    }

    fun searchGenre(genreName: String) {
        // KMK -->
        val source = source
        // KMK <--
        if (source !is AnimeCatalogueSource) return
        selectSavedSearchJob?.cancel()
        val defaultFilters = source.getFilterList()
        var genreExists = false

        filter@ for (sourceFilter in defaultFilters) {
            if (sourceFilter is AnimeSourceModelFilter.Group<*>) {
                for (filter in sourceFilter.state) {
                    if (filter is AnimeSourceModelFilter<*> && filter.name.equals(genreName, true)) {
                        when (filter) {
                            is AnimeSourceModelFilter.TriState -> filter.state = 1
                            is AnimeSourceModelFilter.CheckBox -> filter.state = true
                            else -> {}
                        }
                        genreExists = true
                        break@filter
                    }
                }
            } else if (sourceFilter is AnimeSourceModelFilter.Select<*>) {
                val index = sourceFilter.values.filterIsInstance<String>()
                    .indexOfFirst { it.equals(genreName, true) }

                if (index != -1) {
                    sourceFilter.state = index
                    genreExists = true
                    break
                }
            }
        }
        state.update {
            val listing = if (genreExists) {
                Listing.Search(query = null, filters = defaultFilters)
            } else {
                Listing.Search(query = genreName, filters = defaultFilters)
            }
            it.copy(
                filters = defaultFilters,
                listing = listing,
                toolbarQuery = listing.query,
            )
        }
    }

    /**
     * Adds or removes an anime from the library.
     *
     * @param anime the anime to update.
     */
    fun changeAnimeFavorite(anime: Anime) {
        viewModelScope.launch {
            var new = anime.copy(
                favorite = !anime.favorite,
                dateAdded = when (anime.favorite) {
                    true -> 0
                    false -> Instant.now().toEpochMilli()
                },
            )

            if (!new.favorite) {
                new = new.removeCovers(coverCache)
                new = new.removeBackgrounds(backgroundCache)
            } else {
                setAnimeDefaultEpisodeFlags.await(anime)
                addTracks.bindEnhancedTrackers(anime, source)
            }

            updateAnime.await(new.toAnimeUpdate())
        }
    }

    fun addFavorite(anime: Anime) {
        viewModelScope.launch {
            val categories = getCategories()
            val defaultCategoryId = libraryPreferences.defaultAnimeCategory.get()
            val defaultCategory = categories.find { it.id == defaultCategoryId.toLong() }

            when {
                // Default category set
                defaultCategory != null -> {
                    moveAnimeToCategories(anime, defaultCategory)

                    changeAnimeFavorite(anime)
                }

                // Automatic 'Default' or no categories
                defaultCategoryId == 0 || categories.isEmpty() -> {
                    moveAnimeToCategories(anime)

                    changeAnimeFavorite(anime)
                }

                // Choose a category
                else -> {
                    val preselectedIds = getCategories.await(anime.id).map { it.id }
                    setDialog(
                        Dialog.ChangeAnimeCategory(
                            anime,
                            categories.mapAsCheckboxState { it.id in preselectedIds }.toImmutableList(),
                        ),
                    )
                }
            }
        }
    }

    fun startBulkSelection() {
        state.update { it.copy(bulkSelection = emptySet()) }
    }

    fun clearBulkSelection() {
        state.update { if (it.isAddingInBulk) it else it.copy(bulkSelection = null) }
    }

    fun toggleBulkSelection(anime: Anime) {
        state.update { state ->
            val selected = state.bulkSelection ?: return@update state
            if (state.isAddingInBulk || anime.favorite) return@update state
            state.copy(bulkSelection = if (anime.id in selected) selected - anime.id else selected + anime.id)
        }
    }

    fun selectLoadedAnime(anime: List<Anime>) {
        state.update { state ->
            val selected = state.bulkSelection ?: return@update state
            if (state.isAddingInBulk) return@update state
            state.copy(bulkSelection = selected + anime.filterNot { it.favorite }.map { it.id })
        }
    }

    fun prepareBulkAdd(onError: (Throwable) -> Unit) {
        if (state.value.bulkSelection.isNullOrEmpty() || state.value.isAddingInBulk) return
        viewModelScope.launch {
            try {
                val categories = getCategories()
                val defaultId = libraryPreferences.defaultAnimeCategory.get().toLong()
                if (state.value.bulkSelection.isNullOrEmpty()) return@launch
                when {
                    categories.any { it.id == defaultId } -> addSelectedToLibrary(listOf(defaultId), onError)

                    defaultId == 0L || categories.isEmpty() -> addSelectedToLibrary(emptyList(), onError)

                    else -> setDialog(
                        Dialog.BulkAddCategories(
                            categories.mapAsCheckboxState {
                                false
                            }.toImmutableList(),
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }
    }

    fun addSelectedToLibrary(categoryIds: List<Long>, onError: (Throwable) -> Unit) {
        val snapshot = state.value
        val selected = snapshot.bulkSelection.orEmpty()
        if (selected.isEmpty() || snapshot.isAddingInBulk) return
        state.update { it.copy(isAddingInBulk = true, dialog = null) }
        viewModelScope.launch {
            var added = false
            try {
                val entries = selected.mapNotNull { getAnime.await(it) }.filterNot { it.favorite }
                entries.forEach { setAnimeDefaultEpisodeFlags.await(it) }
                val updated = updateAnime.addToLibrary(
                    animeIds = entries.mapTo(mutableSetOf()) { it.id },
                    categoryIds = categoryIds,
                    dateAdded = Instant.now().toEpochMilli(),
                )
                added = true
                entries.filter { it.id in updated }.forEach { anime ->
                    try {
                        addTracks.bindEnhancedTrackers(anime, source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            } finally {
                state.update { it.copy(isAddingInBulk = false, bulkSelection = if (added) null else it.bulkSelection) }
            }
        }
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        return getCategories.subscribe()
            .firstOrNull()
            ?.filterNot { it.isSystemCategory }
            .orEmpty()
    }

    suspend fun getDuplicateAnimelibAnime(anime: Anime): Anime? {
        return getDuplicateAnimelibAnime.await(anime).getOrNull(0)
    }

    private fun moveAnimeToCategories(anime: Anime, vararg categories: Category) {
        moveAnimeToCategories(anime, categories.filter { it.id != 0L }.map { it.id })
    }

    fun moveAnimeToCategories(anime: Anime, categoryIds: List<Long>) {
        viewModelScope.launchIO {
            setAnimeCategories.await(
                animeId = anime.id,
                categoryIds = categoryIds.toList(),
            )
        }
    }

    fun openFilterSheet() {
        setDialog(Dialog.Filter)
    }

    fun showMigrateDialog(currentAnimeId: Long, target: Anime) {
        viewModelScope.launch {
            val currentAnime = getAnime.await(currentAnimeId) ?: return@launch
            setDialog(Dialog.Migrate(newAnime = target, oldAnime = currentAnime))
        }
    }

    fun setDialog(dialog: Dialog?) {
        state.update { it.copy(dialog = dialog) }
    }

    fun setToolbarQuery(query: String?) {
        state.update { it.copy(toolbarQuery = query) }
    }

    sealed class Listing(open val query: String?, open val filters: FilterList) {
        data object Popular : Listing(
            query = GetRemoteAnime.QUERY_POPULAR,
            filters = FilterList(),
        )
        data object Latest : Listing(
            query = GetRemoteAnime.QUERY_LATEST,
            filters = FilterList(),
        )
        data class Search(
            override val query: String?,
            override val filters: FilterList,
            // KMK -->
            val savedSearchId: Long? = null,
            // KMK <--
        ) : Listing(
            query = query,
            filters = filters,
        )

        companion object {
            fun valueOf(query: String?): Listing {
                return when (query) {
                    GetRemoteAnime.QUERY_POPULAR -> Popular
                    GetRemoteAnime.QUERY_LATEST -> Latest
                    else -> Search(query = query, filters = FilterList()) // filters are filled in later
                }
            }
        }
    }

    sealed interface Dialog {
        data object Filter : Dialog
        data class RemoveAnime(val anime: Anime) : Dialog
        data class AddDuplicateAnime(val anime: Anime, val duplicate: Anime) : Dialog
        data class ChangeAnimeCategory(
            val anime: Anime,
            val initialSelection: ImmutableList<CheckboxState.State<Category>>,
        ) : Dialog
        data class Migrate(val newAnime: Anime, val oldAnime: Anime) : Dialog

        // SY -->
        data class DeleteSavedSearch(val idToDelete: Long, val name: String) : Dialog
        data class CreateSavedSearch(val currentSavedSearches: ImmutableList<String>) : Dialog
        data class BulkAddCategories(val initialSelection: ImmutableList<CheckboxState.State<Category>>) : Dialog
        // SY <--
    }

    @Immutable
    data class State(
        val listing: Listing,
        val filters: FilterList = FilterList(),
        val toolbarQuery: String? = null,
        val dialog: Dialog? = null,
        // SY -->
        val savedSearches: ImmutableList<EXHSavedSearch> = persistentListOf(),
        val filterable: Boolean = true,
        // SY <--
        val listingReady: Boolean = true,
        val bulkSelection: Set<Long>? = null,
        val isAddingInBulk: Boolean = false,
    ) {
        val isUserQuery get() = listing is Listing.Search && !listing.query.isNullOrEmpty()
    }

    // KMK -->
    private fun reloadSavedSearches() {
        viewModelScope.launchIO {
            getExhSavedSearch.await(source.id, (source as AnimeCatalogueSource)::getFilterList)
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, EXHSavedSearch::name))
                .let { savedSearches ->
                    state.update { it.copy(savedSearches = savedSearches.toImmutableList()) }
                }
        }
    }
    // KMK <--

    // EXH -->

    /** Show a dialog to enter name for new saved search */
    fun onSaveSearch() {
        viewModelScope.launchIO {
            val names = state.value.savedSearches.map { it.name }.toImmutableList()
            state.update { it.copy(dialog = Dialog.CreateSavedSearch(names)) }
        }
    }

    /** Open a saved search */
    fun onSavedSearch(
        loadedSearch: EXHSavedSearch,
        onToast: (StringResource) -> Unit,
    ) {
        val source = source as? AnimeCatalogueSource ?: return
        selectSavedSearchJob?.cancel()
        selectSavedSearchJob = viewModelScope.launch {
            val search = getExhSavedSearch.awaitOne(loadedSearch.id, source::getFilterList)
            if (search == null || !selectSavedSearch(search)) {
                onToast(TLMR.strings.save_search_invalid)
            }
        }
    }

    private fun selectSavedSearch(search: EXHSavedSearch): Boolean {
        val filters = search.filterList ?: return false
        state.update {
            it.copy(
                listing = Listing.Search(search.query, filters, search.id),
                filters = filters,
                toolbarQuery = search.query,
                listingReady = true,
                dialog = null,
            )
        }
        return true
    }

    /** Show dialog to delete saved search */
    fun onSavedSearchPress(search: EXHSavedSearch) {
        state.update { it.copy(dialog = Dialog.DeleteSavedSearch(search.id, search.name)) }
    }

    /** Save a search */
    fun saveSearch(
        name: String,
    ) {
        // KMK -->
        val source = source
        // KMK <--
        if (source !is AnimeCatalogueSource) return
        viewModelScope.launchNonCancellable {
            val query = state.value.toolbarQuery?.takeUnless {
                it.isBlank() || it == GetRemoteAnime.QUERY_POPULAR || it == GetRemoteAnime.QUERY_LATEST
            }?.trim()
            val filterList = state.value.filters.ifEmpty { source.getFilterList() }
            insertSavedSearch.await(
                SavedSearch(
                    id = -1,
                    source = source.id,
                    name = name.trim(),
                    query = query,
                    filtersJson = runCatching {
                        filterSerializer.serialize(filterList).ifEmpty { null }?.let { Json.encodeToString(it) }
                    }.getOrNull(),
                ),
            )
        }
    }

    fun deleteSearch(savedSearchId: Long) {
        viewModelScope.launchNonCancellable {
            deleteSavedSearchById.await(savedSearchId)
        }
    }
    // EXH <--
}
