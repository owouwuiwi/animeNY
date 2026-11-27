package eu.kanade.tachiyomi.ui.library.manga

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastDistinctBy
import androidx.compose.ui.util.fastFilter
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastMap
import androidx.compose.ui.util.fastMapNotNull
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.core.preference.PreferenceMutableState
import eu.kanade.core.preference.asState
import eu.kanade.core.util.fastFilterNot
import eu.kanade.core.util.fastPartition
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.library.components.LibraryToolbarTitle
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.track.TrackStatus
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.library.LibrarySearchAlias
import eu.kanade.tachiyomi.ui.library.LinkedLibraryRow
import eu.kanade.tachiyomi.util.chapter.getNextUnread
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import mihon.domain.library.model.search.QueryNode
import mihon.feature.library.matches
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.util.lang.compareToWithCollator
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.category.manga.interactor.GetVisibleMangaCategories
import tachiyomi.domain.category.manga.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryTree
import tachiyomi.domain.entries.applyFilter
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.MangaRemoteUpdate
import tachiyomi.domain.entries.manga.model.MangaUpdate
import tachiyomi.domain.entries.merge.interactor.MergedEntry
import tachiyomi.domain.entries.merge.interactor.ObserveMergedEntry
import tachiyomi.domain.entries.merge.model.EntryMerge
import tachiyomi.domain.entries.merge.model.MergeEntryRef
import tachiyomi.domain.entries.merge.model.MergeMedia
import tachiyomi.domain.entries.merge.repository.EntryMergeRepository
import tachiyomi.domain.entries.merge.service.observeLibraryLinks
import tachiyomi.domain.entries.merge.service.projectLinkedLibrary
import tachiyomi.domain.history.manga.interactor.GetNextChapters
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.manga.model.MangaLibraryGroup
import tachiyomi.domain.library.manga.model.MangaLibrarySort
import tachiyomi.domain.library.manga.model.sort
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.model.groupLibraryEntriesByTag
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.domain.track.manga.interactor.GetTracksPerManga
import tachiyomi.domain.track.manga.model.MangaTrack
import tachiyomi.i18n.tail.TLMR
import tachiyomi.source.local.entries.manga.LocalMangaSource
import tachiyomi.source.local.entries.manga.isLocal
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Typealias for the library manga, using the category as keys, and list of manga as values.
 */
typealias MangaLibraryMap = Map<Category, List<MangaLibraryItem>>

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Suppress("LargeClass")
class MangaLibraryViewModel(
    entryMerges: EntryMergeRepository,
    observeMergedEntry: ObserveMergedEntry,
    private val getLibraryManga: GetLibraryManga,
    private val getCategories: GetVisibleMangaCategories,
    private val getTracksPerManga: GetTracksPerManga,
    private val getNextChapters: GetNextChapters,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val setReadStatus: SetReadStatus,
    private val updateManga: UpdateManga,
    private val setMangaCategories: SetMangaCategories,
    private val preferences: BasePreferences,
    private val libraryPreferences: LibraryPreferences,
    private val coverCache: MangaCoverCache,
    private val sourceManager: MangaSourceManager,
    private val downloadManager: MangaDownloadManager,
    private val downloadCache: MangaDownloadCache,
    private val trackerManager: TrackerManager,
    // SY -->
    private val getTracks: GetMangaTracks,
    // SY <--
) : ViewModel() {

    val state: StateFlow<MangaLibraryViewModel.State>
        field = MutableStateFlow<MangaLibraryViewModel.State>(State())

    var activeCategoryIndex: Int by libraryPreferences.lastUsedCategory.asState(
        viewModelScope,
    )

    init {
        viewModelScope.launchIO {
            combine(
                state.map { it.searchQuery }.debounce(0.25.seconds),
                combine(
                    getLibraryFlow(),
                    entryMerges.observeLibraryLinks(MergeMedia.Manga, observeMergedEntry::manga),
                    ::Pair,
                ),
                getTracksPerManga.subscribe(),
                combine(
                    getTrackingFilterFlow(),
                    downloadCache.changes,
                    ::Pair,
                ),
                // SY -->
                combine(
                    state.map { it.groupType }.distinctUntilChanged(),
                    libraryPreferences.mangaSortingMode.changes(),
                    ::Pair,
                ),
                // SY <--
            ) { searchQuery, (library, merges), tracks, (trackingFilter, _), (groupType, sort) ->
                val grouped = library.applyGrouping(groupType)
                val projected = if (merges.isEmpty()) {
                    grouped
                } else {
                    val prefs = getLibraryItemPreferencesFlow().first()
                    projectLinkedLibrary(
                        grouped,
                        merges,
                        { row ->
                            row.manga.url.takeIf(String::isNotBlank)?.let { MergeEntryRef(row.manga.source, it) }
                        },
                    ) { category, representative, favorites, group, merged ->
                        linkedLibraryItem(category, representative, favorites, group, merged, prefs)
                    }
                }
                val linkedRows = projected.values.asSequence().flatten()
                    .mapNotNull { row -> row.linked?.let { row.id to it } }
                    .toMap()
                val visible = projected
                    .applyFilters(tracks, trackingFilter)
                    .applySort(tracks, sort.takeIf { groupType != MangaLibraryGroup.BY_DEFAULT }, trackingFilter.keys)
                    .mapValues { (_, value) ->
                        if (searchQuery.isNullOrEmpty()) {
                            value
                        } else {
                            val queryNode = QueryNode.from(searchQuery)
                            value.filter { queryNode.matches(it) }
                        }
                    }
                visible to linkedRows
            }
                .collectLatest { (library, linkedRows) ->
                    state.update { state ->
                        state.copy(
                            isLoading = false,
                            library = library,
                            linkedRows = linkedRows,
                        )
                    }
                }
        }

        combine(
            libraryPreferences.categoryTabs.changes(),
            libraryPreferences.categoryNumberOfItems.changes(),
            libraryPreferences.showContinueReadingButton.changes(),
        ) { a, b, c -> arrayOf(a, b, c) }
            .onEach { (showCategoryTabs, showMangaCount, showMangaContinueButton) ->
                state.update { state ->
                    state.copy(
                        showCategoryTabs = showCategoryTabs,
                        showMangaCount = showMangaCount,
                        showMangaContinueButton = showMangaContinueButton,
                    )
                }
            }
            .launchIn(viewModelScope)

        combine(
            getLibraryItemPreferencesFlow(),
            getTrackingFilterFlow(),
        ) { prefs, trackFilter ->
            (
                listOf(
                    prefs.filterDownloaded,
                    prefs.filterUnread,
                    prefs.filterStarted,
                    prefs.filterBookmarked,
                    prefs.filterCompleted,
                    prefs.filterIntervalCustom,
                ) +
                    trackFilter.values
                ).any { it != TriState.DISABLED }
        }
            .distinctUntilChanged()
            .onEach {
                state.update { state ->
                    state.copy(hasActiveFilters = it)
                }
            }
            .launchIn(viewModelScope)

        // SY -->
        libraryPreferences.groupMangaLibraryBy.changes()
            .onEach {
                state.update { state ->
                    state.copy(groupType = it)
                }
            }
            .launchIn(viewModelScope)
        // SY <--
    }

    private suspend fun MangaLibraryMap.applyFilters(
        trackMap: Map<Long, List<MangaTrack>>,
        trackingFilter: Map<Long, TriState>,
    ): MangaLibraryMap {
        val prefs = getLibraryItemPreferencesFlow().first()
        val downloadedOnly = prefs.globalFilterDownloaded
        val skipOutsideReleasePeriod = prefs.skipOutsideReleasePeriod
        val filterDownloaded = if (downloadedOnly) TriState.ENABLED_IS else prefs.filterDownloaded
        val filterUnread = prefs.filterUnread
        val filterStarted = prefs.filterStarted
        val filterBookmarked = prefs.filterBookmarked
        val filterCompleted = prefs.filterCompleted
        val filterIntervalCustom = prefs.filterIntervalCustom

        val isNotLoggedInAnyTrack = trackingFilter.isEmpty()

        val excludedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_NOT) it.key else null }
        val includedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_IS) it.key else null }
        val trackFiltersIsIgnored = includedTracks.isEmpty() && excludedTracks.isEmpty()

        val filterFnDownloaded: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterDownloaded) { it.isLocal || it.downloadCount > 0 }
        }

        val filterFnUnread: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterUnread) { it.libraryManga.unreadCount > 0 }
        }

        val filterFnStarted: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterStarted) { it.libraryManga.hasStarted }
        }

        val filterFnBookmarked: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterBookmarked) { it.libraryManga.hasBookmarks }
        }

        val filterFnCompleted: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterCompleted) { it.displayManga.status.toInt() == SManga.COMPLETED }
        }

        val filterFnIntervalCustom: (MangaLibraryItem) -> Boolean = {
            if (skipOutsideReleasePeriod) {
                applyFilter(filterIntervalCustom) { it.libraryManga.manga.fetchInterval < 0 }
            } else {
                true
            }
        }

        val filterFnTracking: (MangaLibraryItem) -> Boolean = tracking@{ item ->
            if (isNotLoggedInAnyTrack || trackFiltersIsIgnored) return@tracking true

            val memberIds = item.linked?.snapshot?.members?.values?.map { it.id }.orEmpty().ifEmpty { listOf(item.id) }
            val mangaTracks = memberIds.flatMap { id -> trackMap[id].orEmpty().map { it.trackerId } }

            val isExcluded = excludedTracks.isNotEmpty() && mangaTracks.fastAny { it in excludedTracks }
            val isIncluded = includedTracks.isEmpty() || mangaTracks.fastAny { it in includedTracks }

            !isExcluded && isIncluded
        }

        val filterFn: (MangaLibraryItem) -> Boolean = {
            filterFnDownloaded(it) &&
                filterFnUnread(it) &&
                filterFnStarted(it) &&
                filterFnBookmarked(it) &&
                filterFnCompleted(it) &&
                filterFnIntervalCustom(it) &&
                filterFnTracking(it)
        }

        return mapValues { (_, value) -> value.fastFilter(filterFn) }
    }

    private fun MangaLibraryMap.applySort(
        trackMap: Map<Long, List<MangaTrack>>,
        groupSort: MangaLibrarySort? = null,
        loggedInTrackerIds: Set<Long>,
    ): MangaLibraryMap {
        val sortAlphabetically: (MangaLibraryItem, MangaLibraryItem) -> Int = { i1, i2 ->
            i1.displayManga.title.lowercase().compareToWithCollator(i2.displayManga.title.lowercase())
        }

        val defaultTrackerScoreSortValue = -1.0
        val trackerScores by lazy {
            val trackerMap = trackerManager.getAll(loggedInTrackerIds).associateBy { e -> e.id }
            trackMap.mapValues { entry ->
                when {
                    entry.value.isEmpty() -> null

                    else ->
                        entry.value
                            .mapNotNull { trackerMap[it.trackerId]?.mangaService?.get10PointScore(it) }
                            .average()
                }
            }
        }

        fun MangaLibrarySort.comparator(): Comparator<MangaLibraryItem> = Comparator { i1, i2 ->
            // SY -->
            // Use groupSort when provided, otherwise use the sort from the category
            val currentSort = when {
                groupSort != null -> groupSort
                else -> keys.find { it.id == i1.libraryManga.category }?.sort ?: MangaLibrarySort.default
            }
            // SY <--
            when (currentSort.type) {
                MangaLibrarySort.Type.Alphabetical -> {
                    sortAlphabetically(i1, i2)
                }

                MangaLibrarySort.Type.LastRead -> {
                    i1.libraryManga.lastRead.compareTo(i2.libraryManga.lastRead)
                }

                MangaLibrarySort.Type.LastUpdate -> {
                    i1.libraryManga.manga.lastUpdate.compareTo(i2.libraryManga.manga.lastUpdate)
                }

                MangaLibrarySort.Type.UnreadCount -> when {
                    // Ensure unread content comes first
                    i1.libraryManga.unreadCount == i2.libraryManga.unreadCount -> 0

                    i1.libraryManga.unreadCount == 0L -> if (currentSort.isAscending) 1 else -1

                    i2.libraryManga.unreadCount == 0L -> if (currentSort.isAscending) -1 else 1

                    else -> i1.libraryManga.unreadCount.compareTo(i2.libraryManga.unreadCount)
                }

                MangaLibrarySort.Type.TotalChapters -> {
                    i1.libraryManga.totalChapters.compareTo(i2.libraryManga.totalChapters)
                }

                MangaLibrarySort.Type.LatestChapter -> {
                    i1.libraryManga.latestUpload.compareTo(i2.libraryManga.latestUpload)
                }

                MangaLibrarySort.Type.ChapterFetchDate -> {
                    i1.libraryManga.chapterFetchedAt.compareTo(i2.libraryManga.chapterFetchedAt)
                }

                MangaLibrarySort.Type.DateAdded -> {
                    compareValues(i1.libraryManga.manga.favoriteAt, i2.libraryManga.manga.favoriteAt)
                }

                MangaLibrarySort.Type.TrackerMean -> {
                    val item1Score = trackerScores[i1.libraryManga.id] ?: defaultTrackerScoreSortValue
                    val item2Score = trackerScores[i2.libraryManga.id] ?: defaultTrackerScoreSortValue
                    item1Score.compareTo(item2Score)
                }

                MangaLibrarySort.Type.Random -> {
                    error("Why Are We Still Here? Just To Suffer?")
                }
            }
        }

        return mapValues { (key, value) ->
            if (key.sort.type == MangaLibrarySort.Type.Random) {
                return@mapValues value.shuffled(Random(libraryPreferences.randomMangaSortSeed.get()))
            }

            // Use groupSort if we're in a grouped mode, otherwise use the category's sort
            val sortMode = groupSort ?: key.sort
            val comparator = sortMode.comparator()
                .let { if (sortMode.isAscending) it else it.reversed() }
                .thenComparator(sortAlphabetically)

            value.sortedWith(comparator)
        }
    }

    private fun getLibraryItemPreferencesFlow(): Flow<ItemPreferences> {
        return combine(
            libraryPreferences.downloadBadge.changes(),
            libraryPreferences.unreadBadge.changes(),
            libraryPreferences.localBadge.changes(),
            libraryPreferences.languageBadge.changes(),
            libraryPreferences.autoUpdateMangaRestrictions.changes(),

            preferences.downloadedOnly.changes(),
            libraryPreferences.filterDownloadedManga.changes(),
            libraryPreferences.filterUnread.changes(),
            libraryPreferences.filterStarted.changes(),
            libraryPreferences.filterBookmarked.changes(),
            libraryPreferences.filterCompleted.changes(),
            libraryPreferences.filterIntervalCustom.changes(),
        ) {
            ItemPreferences(
                downloadBadge = it[0] as Boolean,
                unreadBadge = it[1] as Boolean,
                localBadge = it[2] as Boolean,
                languageBadge = it[3] as Boolean,
                skipOutsideReleasePeriod = LibraryPreferences.ENTRY_OUTSIDE_RELEASE_PERIOD in (it[4] as Set<*>),
                globalFilterDownloaded = it[5] as Boolean,
                filterDownloaded = it[6] as TriState,
                filterUnread = it[7] as TriState,
                filterStarted = it[8] as TriState,
                filterBookmarked = it[9] as TriState,
                filterCompleted = it[10] as TriState,
                filterIntervalCustom = it[11] as TriState,
            )
        }
    }

    /**
     * Get the categories and all its manga from the database.
     */
    private fun getLibraryFlow(): Flow<MangaLibraryMap> {
        val libraryMangasFlow = combine(
            getLibraryManga.subscribe(),
            getLibraryItemPreferencesFlow(),
            downloadCache.changes,
        ) { libraryMangaList, prefs, _ ->
            libraryMangaList
                .map { libraryManga ->
                    // Display mode based on user preference: take it from global library setting or category
                    MangaLibraryItem(
                        libraryManga = libraryManga,
                        downloadCount = downloadManager.getDownloadCount(libraryManga.manga),
                        unreadCount = libraryManga.unreadCount,
                        isLocal = libraryManga.manga.isLocal(),
                        sourceName = sourceManager.getOrStub(libraryManga.manga.source).name.lowercase(),
                        sourceLanguage = sourceManager.getOrStub(libraryManga.manga.source).lang,
                        badges = MangaLibraryItem.Badges(
                            downloadCount = if (prefs.downloadBadge) {
                                downloadManager.getDownloadCount(libraryManga.manga)
                            } else {
                                0
                            },
                            unreadCount = if (prefs.unreadBadge) {
                                libraryManga.unreadCount
                            } else {
                                0
                            },
                            isLocal = if (prefs.localBadge) {
                                libraryManga.manga.isLocal()
                            } else {
                                false
                            },
                            sourceLanguage = if (prefs.languageBadge) {
                                sourceManager.getOrStub(libraryManga.manga.source).lang
                            } else {
                                ""
                            },
                        ),
                    )
                }
                .groupBy { it.libraryManga.category }
        }

        return combine(getCategories.subscribe(), libraryMangasFlow) { categories, libraryManga ->
            val displayCategories = if (libraryManga.isNotEmpty() && !libraryManga.containsKey(0)) {
                categories.fastFilterNot { it.isSystemCategory }
            } else {
                categories
            }

            CategoryTree(displayCategories).inHierarchyOrder().associateWith { libraryManga[it.id].orEmpty() }
        }
    }

    private suspend fun linkedLibraryItem(
        category: Category,
        representative: MangaLibraryItem,
        favorites: List<MangaLibraryItem>,
        group: EntryMerge,
        merged: MergedEntry<Manga, Chapter>,
        prefs: ItemPreferences,
    ): MangaLibraryItem {
        val metadata = merged.metadata ?: representative.manga
        val source = sourceManager.getOrStub(metadata.source)
        val parts = merged.parts.map { it.value }
        val progress = representative.libraryManga.copy(
            category = category.id,
            totalChapters = parts.size.toLong(),
            readCount = parts.count { it.read }.toLong(),
            bookmarkCount = parts.count { it.bookmark }.toLong(),
            latestUpload = parts.maxOfOrNull { it.dateUpload } ?: 0L,
            chapterFetchedAt = parts.maxOfOrNull { it.dateFetch } ?: 0L,
            lastRead = favorites.maxOf { it.libraryManga.lastRead },
        )
        val downloadCount = merged.parts.count { part ->
            val owner = merged.members[part.member] ?: return@count false
            isDownloaded(owner, part.value)
        }
        val linked = LinkedLibraryRow(
            group = group,
            snapshot = merged,
            favoriteMembers = favorites.map { it.manga },
            aliases = merged.members.values.map { member ->
                val memberSource = sourceManager.getOrStub(member.source)
                LibrarySearchAlias(member, memberSource.name.lowercase(), memberSource.lang)
            },
        )
        return MangaLibraryItem(
            libraryManga = progress,
            downloadCount = downloadCount,
            unreadCount = progress.unreadCount,
            isLocal = merged.members.values.any { it.isLocal() },
            sourceName = source.name.lowercase(),
            sourceLanguage = source.lang,
            badges = MangaLibraryItem.Badges(
                downloadCount = if (prefs.downloadBadge) downloadCount else 0,
                unreadCount = if (prefs.unreadBadge) progress.unreadCount else 0L,
                isLocal = prefs.localBadge && metadata.isLocal(),
                sourceLanguage = if (prefs.languageBadge) source.lang else "",
            ),
            displayManga = metadata,
            linked = linked,
        )
    }

    private fun isDownloaded(owner: Manga, part: Chapter) = downloadManager.isChapterDownloaded(
        part.name,
        part.scanlator,
        part.url,
        owner.title,
        owner.source,
    )

    // SY -->
    private fun MangaLibraryMap.applyGrouping(groupType: Int): MangaLibraryMap {
        val items = when (groupType) {
            MangaLibraryGroup.BY_DEFAULT -> this

            MangaLibraryGroup.UNGROUPED -> {
                mapOf(
                    Category(
                        0,
                        preferences.context.getString(R.string.ungrouped),
                        0,
                        0,
                        false,
                    ) to
                        values.flatten().distinctBy { it.libraryManga.manga.id },
                )
            }

            else -> {
                getGroupedMangaItems(
                    groupType = groupType,
                    libraryManga = this.values.flatten().distinctBy { it.libraryManga.manga.id },
                )
            }
        }

        return items
    }
    // SY <--

    /**
     * Flow of tracking filter preferences
     *
     * @return map of track id with the filter value
     */
    private fun getTrackingFilterFlow(): Flow<Map<Long, TriState>> {
        return trackerManager.loggedInTrackersFlow().flatMapLatest { loggedInTrackers ->
            if (loggedInTrackers.isEmpty()) return@flatMapLatest flowOf(emptyMap())

            val prefFlows = loggedInTrackers.map { tracker ->
                libraryPreferences.filterTrackedManga(tracker.id.toInt()).changes()
            }
            combine(prefFlows) {
                loggedInTrackers
                    .mapIndexed { index, tracker -> tracker.id to it[index] }
                    .toMap()
            }
        }
    }

    /**
     * Returns the common categories for the given list of manga.
     *
     * @param mangas the list of manga.
     */
    private suspend fun getCommonCategories(mangas: List<Manga>): Collection<Category> {
        if (mangas.isEmpty()) return emptyList()
        return mangas
            .map { getCategories.await(it.id).toSet() }
            .reduce { set1, set2 -> set1.intersect(set2) }
    }

    suspend fun getNextUnreadChapter(manga: Manga): Chapter? {
        state.value.linkedRows[manga.id]?.let { linked ->
            val downloadedOnly = preferences.downloadedOnly.get()
            return linked.snapshot.parts.firstOrNull { part ->
                val owner = linked.snapshot.members[part.member] ?: return@firstOrNull false
                !part.value.read && (!downloadedOnly || owner.isLocal() || isDownloaded(owner, part.value))
            }?.value
        }
        return getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true)
            .getNextUnread(manga, preferences.downloadedOnly.get(), downloadManager)
    }

    /**
     * Returns the mix (non-common) categories for the given list of manga.
     *
     * @param mangas the list of manga.
     */
    private suspend fun getMixCategories(mangas: List<Manga>): Collection<Category> {
        if (mangas.isEmpty()) return emptyList()
        val mangaCategories = mangas.map { getCategories.await(it.id).toSet() }
        val common = mangaCategories.reduce { set1, set2 -> set1.intersect(set2) }
        return mangaCategories.flatten().distinct().subtract(common)
    }

    fun runDownloadActionSelection(action: DownloadAction) {
        val snapshot = state.value
        val amount = when (action) {
            DownloadAction.NEXT_1_ITEM -> 1

            DownloadAction.NEXT_5_ITEMS -> 5

            DownloadAction.NEXT_10_ITEMS -> 10

            DownloadAction.NEXT_25_ITEMS -> 25

            DownloadAction.UNVIEWED_ITEMS -> null

            DownloadAction.BOOKMARKED_ITEMS -> {
                clearSelection()
                return
            }
        }
        downloadUnreadChapters(snapshot.selection.filterNot { it.id in snapshot.linkedRows }.map { it.manga }, amount)
        viewModelScope.launchNonCancellable {
            snapshot.selection.mapNotNull { snapshot.linkedRows[it.id] }.forEach { linked ->
                val chapters = linked.snapshot.parts.asSequence().mapNotNull { part ->
                    val owner = linked.snapshot.members[part.member] ?: return@mapNotNull null
                    if (owner.isLocal() || part.value.read || isDownloaded(owner, part.value) ||
                        downloadManager.getQueuedDownloadOrNull(part.partId) != null
                    ) {
                        return@mapNotNull null
                    }
                    owner to part.value
                }
                val pending = if (amount == null) chapters else chapters.take(amount)
                pending.groupBy({ it.first }, { it.second }).forEach { (owner, items) ->
                    downloadManager.downloadChapters(owner, items)
                }
            }
        }
        clearSelection()
    }

    /**
     * Queues the amount specified of unread chapters from the list of mangas given.
     *
     * @param mangas the list of manga.
     * @param amount the amount to queue or null to queue all
     */
    private fun downloadUnreadChapters(mangas: List<Manga>, amount: Int?) {
        viewModelScope.launchNonCancellable {
            mangas.forEach { manga ->
                val chapters = getNextChapters.await(manga.id)
                    .fastFilterNot { chapter ->
                        downloadManager.getQueuedDownloadOrNull(chapter.id) != null ||
                            downloadManager.isChapterDownloaded(
                                chapter.name,
                                chapter.scanlator,
                                chapter.url,
                                manga.title,
                                manga.source,
                            )
                    }
                    .let { if (amount != null) it.take(amount) else it }

                downloadManager.downloadChapters(manga, chapters)
            }
        }
    }

    /**
     * Marks mangas' chapters read status.
     */
    fun markReadSelection(read: Boolean) {
        val snapshot = state.value
        viewModelScope.launchNonCancellable {
            snapshot.selection.forEach { row ->
                val linked = snapshot.linkedRows[row.id]
                if (linked == null) {
                    setReadStatus.await(manga = row.manga, read = read)
                } else {
                    val parts = linked.snapshot.parts.map { it.value }.toTypedArray()
                    setReadStatus.await(read = read, chapters = parts)
                }
            }
        }
        clearSelection()
    }

// SY -->
    fun resetInfo() {
        state.value.selectedEntries.fastForEach { manga ->
            val mangaInfo = MangaRemoteUpdate(
                id = manga.id,
                title = null,
                author = null,
                artist = null,
                thumbnailUrl = null,
                description = null,
                genre = null,
                status = manga.ogStatus,
                updateStrategy = manga.updateStrategy,
                memo = manga.memo,
                initialized = manga.initialized,
                coverLastModified = null,
            )

            viewModelScope.launchNonCancellable {
                updateManga.await(mangaInfo)
            }
        }
        clearSelection()
    }
// SY <--

    /**
     * Remove the selected manga.
     *
     * @param mangaList the list of manga to delete.
     * @param deleteFromLibrary whether to delete manga from library.
     * @param deleteChapters whether to delete downloaded chapters.
     */
    fun removeMangas(mangaList: List<Manga>, deleteFromLibrary: Boolean, deleteChapters: Boolean) {
        viewModelScope.launchNonCancellable {
            val mangaToDelete = mangaList.distinctBy { it.id }

            if (deleteFromLibrary) {
                val toDelete = mangaToDelete.map {
                    it.removeCovers(coverCache)
                    MangaUpdate(it.id) {
                        favoriteAt = null
                    }
                }
                updateManga.awaitAll(toDelete)
            }

            if (deleteChapters) {
                mangaToDelete.forEach { manga ->
                    val source = sourceManager.get(manga.source) as? HttpSource
                    if (source != null) {
                        downloadManager.deleteManga(manga, source)
                    }
                }
            }
        }
    }

    /**
     * Bulk update categories of manga using old and new common categories.
     *
     * @param mangaList the list of manga to move.
     * @param addCategories the categories to add for all mangas.
     * @param removeCategories the categories to remove in all mangas.
     */
    fun setMangaCategories(
        mangaList: List<Manga>,
        addCategories: List<Long>,
        removeCategories: List<Long>,
    ) {
        viewModelScope.launchNonCancellable {
            mangaList.forEach { manga ->
                val categoryIds = getCategories.await(manga.id)
                    .map { it.id }
                    .subtract(removeCategories.toSet())
                    .plus(addCategories)
                    .toList()

                setMangaCategories.await(manga.id, categoryIds)
            }
        }
    }

    fun getDisplayMode(): PreferenceMutableState<LibraryDisplayMode> {
        return libraryPreferences.displayMode.asState(viewModelScope)
    }

    fun getColumnsPreferenceForCurrentOrientation(isLandscape: Boolean): PreferenceMutableState<Int> {
        return (
            if (isLandscape) {
                libraryPreferences.mangaLandscapeColumns
            } else {
                libraryPreferences.mangaPortraitColumns
            }
            ).asState(
            viewModelScope,
        )
    }

    suspend fun getRandomLibraryItemForCurrentCategory(): MangaLibraryItem? {
        return withIOContext {
            val snapshot = state.value
            val category = snapshot.categories.getOrNull(activeCategoryIndex) ?: return@withIOContext null
            snapshot.getLibraryItemsByCategoryId(category.id)?.randomOrNull()
        }
    }

    fun showSettingsDialog() {
        state.update { it.copy(dialog = Dialog.SettingsSheet) }
    }

    fun clearSelection() {
        state.update { it.copy(selection = persistentListOf()) }
    }

    fun toggleSelection(manga: LibraryManga) {
        state.update { state ->
            val newSelection = state.selection.mutate { list ->
                if (list.fastAny { it.id == manga.id }) {
                    list.removeAll { it.id == manga.id }
                } else {
                    list.add(manga)
                }
            }
            state.copy(selection = newSelection)
        }
    }

    /**
     * Selects all mangas between and including the given manga and the last pressed manga from the
     * same category as the given manga
     */
    fun toggleRangeSelection(manga: LibraryManga) {
        state.update { state ->
            val newSelection = state.selection.mutate { list ->
                val lastSelected = list.lastOrNull()
                if (lastSelected?.category != manga.category) {
                    list.add(manga)
                    return@mutate
                }

                val items = state.getLibraryItemsByCategoryId(manga.category)
                    ?.fastMap { it.libraryManga }.orEmpty()
                val lastMangaIndex = items.indexOfFirst { it.id == lastSelected.id }
                val curMangaIndex = items.indexOfFirst { it.id == manga.id }
                if (lastMangaIndex < 0 || curMangaIndex < 0) {
                    if (list.none { it.id == manga.id }) list.add(manga)
                    return@mutate
                }

                val selectedIds = list.fastMap { it.id }
                val selectionRange = when {
                    lastMangaIndex < curMangaIndex -> IntRange(lastMangaIndex, curMangaIndex)

                    curMangaIndex < lastMangaIndex -> IntRange(curMangaIndex, lastMangaIndex)

                    // We shouldn't reach this point
                    else -> return@mutate
                }
                val newSelections = selectionRange.mapNotNull { index ->
                    items[index].takeUnless { it.id in selectedIds }
                }
                list.addAll(newSelections)
            }
            state.copy(selection = newSelection)
        }
    }

    fun selectAll(index: Int) {
        state.update { state ->
            val newSelection = state.selection.mutate { list ->
                val categoryId = state.categories.getOrNull(index)?.id ?: -1
                val selectedIds = list.fastMap { it.id }
                state.getLibraryItemsByCategoryId(categoryId)
                    ?.fastMapNotNull { item ->
                        item.libraryManga.takeUnless { it.id in selectedIds }
                    }
                    ?.let { list.addAll(it) }
            }
            state.copy(selection = newSelection)
        }
    }

    fun invertSelection(index: Int) {
        state.update { state ->
            val newSelection = state.selection.mutate { list ->
                val categoryId = state.categories.getOrNull(index)?.id ?: return@mutate
                val items = state.getLibraryItemsByCategoryId(categoryId)?.fastMap { it.libraryManga }.orEmpty()
                val selectedIds = list.fastMap { it.id }
                val (toRemove, toAdd) = items.fastPartition { it.id in selectedIds }
                val toRemoveIds = toRemove.fastMap { it.id }
                list.removeAll { it.id in toRemoveIds }
                list.addAll(toAdd)
            }
            state.copy(selection = newSelection)
        }
    }

    fun search(query: String?) {
        state.update { it.copy(searchQuery = query) }
    }

    fun openChangeCategoryDialog() {
        viewModelScope.launchIO {
            // Create a copy of selected manga
            val mangaList = state.value.selectedEntries

            // Hide the default category because it has a different behavior than the ones from db.
            val categories = state.value.categories.filter { it.id != 0L }

            // Get indexes of the common categories to preselect.
            val common = getCommonCategories(mangaList)
            // Get indexes of the mix categories to preselect.
            val mix = getMixCategories(mangaList)
            val preselected = categories
                .map {
                    when (it) {
                        in common -> CheckboxState.State.Checked(it)
                        in mix -> CheckboxState.TriState.Exclude(it)
                        else -> CheckboxState.State.None(it)
                    }
                }
                .toImmutableList()
            state.update { it.copy(dialog = Dialog.ChangeCategory(mangaList, preselected)) }
        }
    }

    fun openDeleteMangaDialog() {
        val snapshot = state.value
        val entries = snapshot.selectedEntries
        val expandedEntryCount = entries.size.takeIf { it > snapshot.selection.size }
        state.update { it.copy(dialog = Dialog.DeleteManga(entries, expandedEntryCount)) }
    }

    fun closeDialog() {
        state.update { it.copy(dialog = null) }
    }

    sealed interface Dialog {
        data object SettingsSheet : Dialog
        data class ChangeCategory(
            val manga: List<Manga>,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
        ) : Dialog
        data class DeleteManga(val manga: List<Manga>, val expandedEntryCount: Int?) : Dialog
    }

    // SY -->

    /** Returns first unread chapter of a manga */
    suspend fun getFirstUnread(manga: Manga): Chapter? {
        return getNextChapters.await(manga.id).firstOrNull()
    }

    @Suppress("MagicNumber", "LongMethod", "CyclomaticComplexMethod")
    private fun getGroupedMangaItems(
        groupType: Int,
        libraryManga: List<MangaLibraryItem>,
    ): MangaLibraryMap {
        val context = preferences.context
        return when (groupType) {
            MangaLibraryGroup.BY_TRACK_STATUS -> {
                val tracks = runBlocking { getTracks.await() }.groupBy { it.mangaId }
                libraryManga.groupBy { item ->
                    val status = tracks[item.libraryManga.manga.id]?.firstNotNullOfOrNull { track ->
                        TrackStatus.parseTrackerStatus(track.trackerId, track.status)
                    } ?: TrackStatus.OTHER

                    status.int
                }.mapKeys { (id) ->
                    Category(
                        id = id,
                        name = TrackStatus.entries
                            .find { it.int == id }
                            .let { it ?: TrackStatus.OTHER }
                            .let { context.getString(it.res) },
                        order = TrackStatus.entries.toTypedArray().indexOfFirst {
                            it.int == id
                        }.takeUnless { it == -1 }?.toLong() ?: TrackStatus.OTHER.ordinal.toLong(),
                        flags = 0,
                        hidden = false,
                    )
                }
            }

            MangaLibraryGroup.BY_SOURCE -> {
                val sourceMap = runBlocking {
                    libraryManga.map { it.libraryManga.manga.source }.distinct().associateWith {
                        sourceManager.getOrStub(it)
                    }
                }
                val sources: List<Long>
                libraryManga.groupBy { item ->
                    item.libraryManga.manga.source
                }.also {
                    sources = it.keys
                        .mapNotNull { sourceMap[it] }
                        .sortedWith(
                            compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.ifBlank { it.id.toString() } },
                        )
                        .map { it.id }
                }.mapKeys {
                    Category(
                        id = it.key,
                        name = if (it.key == LocalMangaSource.ID) {
                            context.getString(R.string.local_source)
                        } else {
                            val source = sourceMap[it.key]
                            source?.name?.ifBlank { source.id.toString() } ?: it.key.toString()
                        },
                        order = sources.indexOf(it.key).takeUnless { it == -1 }?.toLong() ?: Long.MAX_VALUE,
                        flags = 0,
                        hidden = false,
                    )
                }
            }

            MangaLibraryGroup.BY_TAG -> {
                groupLibraryEntriesByTag(libraryManga) { it.libraryManga.manga.genre }.mapIndexed { order, group ->
                    Category(
                        id = group.id,
                        name = group.tag ?: context.stringResource(TLMR.strings.ungrouped),
                        order = order.toLong(),
                        flags = 0,
                        hidden = false,
                    ) to group.entries
                }.toMap()
            }

            else -> {
                libraryManga.groupBy { item ->
                    item.libraryManga.manga.status
                }.mapKeys {
                    Category(
                        id = it.key + 1,
                        name = when (it.key) {
                            SManga.ONGOING.toLong() -> context.getString(R.string.ongoing)

                            SManga.LICENSED.toLong() -> context.getString(R.string.licensed)

                            SManga.CANCELLED.toLong() -> context.getString(R.string.cancelled)

                            SManga.ON_HIATUS.toLong() -> context.getString(R.string.on_hiatus)

                            SManga.PUBLISHING_FINISHED.toLong() -> context.getString(
                                R.string.publishing_finished,
                            )

                            SManga.COMPLETED.toLong() -> context.getString(R.string.completed)

                            else -> context.getString(R.string.unknown)
                        },
                        order = when (it.key) {
                            SManga.ONGOING.toLong() -> 1
                            SManga.LICENSED.toLong() -> 2
                            SManga.CANCELLED.toLong() -> 3
                            SManga.ON_HIATUS.toLong() -> 4
                            SManga.PUBLISHING_FINISHED.toLong() -> 5
                            SManga.COMPLETED.toLong() -> 6
                            else -> 7
                        },
                        flags = 0,
                        hidden = false,
                    )
                }
            }
        }.toSortedMap(compareBy { it.order })
    }

    @Immutable
    private data class ItemPreferences(
        val downloadBadge: Boolean,
        val unreadBadge: Boolean,
        val localBadge: Boolean,
        val languageBadge: Boolean,
        val skipOutsideReleasePeriod: Boolean,

        val globalFilterDownloaded: Boolean,
        val filterDownloaded: TriState,
        val filterUnread: TriState,
        val filterStarted: TriState,
        val filterBookmarked: TriState,
        val filterCompleted: TriState,
        val filterIntervalCustom: TriState,
    )

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val library: MangaLibraryMap = emptyMap(),
        val linkedRows: Map<Long, LinkedLibraryRow<Manga, Chapter>> = emptyMap(),
        val searchQuery: String? = null,
        val selection: PersistentList<LibraryManga> = persistentListOf(),
        val hasActiveFilters: Boolean = false,
        val showCategoryTabs: Boolean = false,
        val showMangaCount: Boolean = false,
        val showMangaContinueButton: Boolean = false,
        val dialog: Dialog? = null,
        // SY -->
        val groupType: Int = MangaLibraryGroup.BY_DEFAULT,
        // SY <--
    ) {
        private val libraryCount by lazy {
            library.values
                .flatten()
                .fastDistinctBy { it.libraryManga.manga.id }
                .size
        }

        val isLibraryEmpty by lazy { libraryCount == 0 }

        val selectionMode = selection.isNotEmpty()

        val selectedEntries: List<Manga>
            get() = selection.flatMap { item -> linkedRows[item.id]?.favoriteMembers ?: listOf(item.manga) }
                .distinctBy { it.id }

        val categories = library.keys.toList()

        // SY -->
        val showResetInfo: Boolean by lazy {
            selectedEntries.fastAny { manga ->
                manga.title != manga.ogTitle ||
                    manga.author != manga.ogAuthor ||
                    manga.artist != manga.ogArtist ||
                    manga.description != manga.ogDescription ||
                    manga.genre != manga.ogGenre ||
                    manga.status != manga.ogStatus
            }
        }
        // SY <--

        fun getLibraryItemsByCategoryId(categoryId: Long): List<MangaLibraryItem>? {
            return library.firstNotNullOfOrNull { (k, v) -> v.takeIf { k.id == categoryId } }
        }

        fun getLibraryItemsByPage(page: Int): List<MangaLibraryItem> {
            return library.values.toTypedArray().getOrNull(page).orEmpty()
        }

        fun getMangaCountForCategory(category: Category): Int? {
            return if (showMangaCount || !searchQuery.isNullOrEmpty()) library[category]?.size else null
        }

        fun getToolbarTitle(
            defaultTitle: String,
            defaultCategoryTitle: String,
            page: Int,
        ): LibraryToolbarTitle {
            val category = categories.getOrNull(page) ?: return LibraryToolbarTitle(defaultTitle)
            val categoryName = category.let {
                if (it.isSystemCategory) defaultCategoryTitle else it.name
            }
            val title = if (showCategoryTabs) defaultTitle else categoryName
            val count = when {
                !showMangaCount -> null

                !showCategoryTabs -> getMangaCountForCategory(category)

                // Whole library count
                else -> libraryCount
            }

            return LibraryToolbarTitle(title, count)
        }
    }
}
