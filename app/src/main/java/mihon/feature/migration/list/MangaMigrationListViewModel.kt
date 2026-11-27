package mihon.feature.migration.list

import androidx.annotation.FloatRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.items.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.manga.getNameForMangaInfo
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import mihon.domain.migration.usecases.MigrateMangaUseCase
import mihon.feature.migration.list.models.MigratingManga
import mihon.feature.migration.list.models.MigratingManga.SearchResult
import mihon.feature.migration.list.models.MigrationProblem
import mihon.feature.migration.list.search.SmartSourceSearchEngine
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.source.manga.service.MangaSourceManager

@AssistedInject
class MangaMigrationListViewModel(
    @Assisted mangaIds: Collection<Long>,
    @Assisted extraSearchQuery: String?,
    private val preferences: SourcePreferences,
    private val sourceManager: MangaSourceManager,
    private val getManga: GetManga,
    private val networkToLocalManga: NetworkToLocalManga,
    private val updateManga: UpdateManga,
    private val syncChaptersWithSource: SyncChaptersWithSource,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val migrateManga: MigrateMangaUseCase,
) : ViewModel() {

    val state: StateFlow<MangaMigrationListViewModel.State>
        field = MutableStateFlow<MangaMigrationListViewModel.State>(State())

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(mangaIds: Collection<Long>, extraSearchQuery: String?): MangaMigrationListViewModel
    }

    private val smartSearchEngine = SmartSourceSearchEngine(extraSearchQuery)

    val items
        inline get() = state.value.items

    private val hideUnmatched = false // preferences.migrationHideUnmatched.get()
    private val hideWithoutUpdates = false // preferences.migrationHideWithoutUpdates.get()

    private val navigateBackChannel = Channel<Unit>()
    val navigateBackEvent = navigateBackChannel.receiveAsFlow()

    private var migrateJob: Job? = null

    init {
        viewModelScope.launchIO {
            val manga = mangaIds
                .map {
                    async {
                        val manga = getManga.await(it) ?: return@async null
                        val chapterInfo = getChapterInfo(it)
                        MigratingManga(
                            manga = manga,
                            chapterCount = chapterInfo.chapterCount,
                            latestChapter = chapterInfo.latestChapter,
                            source = sourceManager.getOrStub(manga.source).getNameForMangaInfo(preferences),
                            parentContext = viewModelScope.coroutineContext,
                        )
                    }
                }
                .awaitAll()
                .filterNotNull()
            state.update { it.copy(items = manga.toPersistentList()) }
            runMigrations(manga)
        }
    }

    private suspend fun getChapterInfo(id: Long) = getChaptersByMangaId.await(id).let { chapters ->
        ChapterInfo(
            latestChapter = chapters.maxOfOrNull { it.chapterNumber },
            chapterCount = chapters.size,
        )
    }

    private suspend fun runMigrations(items: List<MigratingManga>) {
        val semaphore = Semaphore(3)
        val deepSearchMode = false // preferences.migrationDeepSearchMode.get()
        val prioritizeByChapters = false // preferences.migrationPrioritizeByChapters.get()
        val sourceIds = preferences.migrationMangaSources.get()

        items.forEach { manga ->
            manga.migrationScope.launch {
                semaphore.withPermit {
                    val result = searchManga(manga.manga, sourceIds, deepSearchMode, prioritizeByChapters)
                    manga.searchResult.value = result?.first?.toSuccessSearchResult() ?: SearchResult.NotFound

                    if (result != null && result.first.thumbnailUrl == null) {
                        try {
                            val newManga = compatibleMigrationSourceCall(result.first.source) {
                                sourceManager.getOrStub(result.first.source).getMangaDetails(result.first.toSManga())
                            }
                            if (newManga != null) {
                                updateManga.awaitUpdateFromSource(result.first, newManga, true)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }

                    if (result == null && hideUnmatched) {
                        removeManga(manga.manga.id)
                    }
                    updateMigrationProgress()
                }
            }
        }
    }

    private suspend fun searchManga(
        manga: Manga,
        sourceIds: List<Long>,
        deepSearchMode: Boolean,
        prioritizeByChapters: Boolean,
    ): Pair<Manga, ChapterInfo>? {
        val sources = sourceIds
            .mapNotNull { sourceManager.get(it) as? CatalogueSource }

        return if (prioritizeByChapters) {
            coroutineScope {
                val results = sources.map { source ->
                    async { searchSource(manga, source, deepSearchMode) }
                }
                    .awaitAll()
                    .filterNotNull()

                results.maxByOrNull { it.second.latestChapter ?: 0.0 }
            }
        } else {
            for (source in sources) {
                val result = searchSource(manga, source, deepSearchMode)
                if (result != null) return result
            }
            null
        }
    }

    private suspend fun searchSource(
        manga: Manga,
        source: CatalogueSource,
        deepSearchMode: Boolean,
    ): Pair<Manga, ChapterInfo>? {
        return try {
            val searchResult = compatibleMigrationSourceCall(source.id) {
                if (deepSearchMode) {
                    smartSearchEngine.deepSearch(source, manga.title)
                } else {
                    smartSearchEngine.regularSearch(source, manga.title)
                }
            } ?: return null

            if (searchResult.url == manga.url && source.id == manga.source) return null

            val localManga = networkToLocalManga.await(searchResult)
            try {
                val chapters = compatibleMigrationSourceCall(source.id) {
                    source.getChapterList(localManga.toSManga())
                } ?: return null
                syncChaptersWithSource.await(chapters, localManga, source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
            localManga to getChapterInfo(localManga.id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun updateMigrationProgress() {
        state.update { state ->
            state.copy(
                finishedCount = items.count { it.searchResult.value != SearchResult.Searching },
                migrationComplete = migrationComplete(),
            )
        }
    }

    private fun migrationComplete() = items.all { it.searchResult.value != SearchResult.Searching } &&
        items.any { it.searchResult.value is SearchResult.Success }

    fun migrateMangas() {
        migrateMangas(replace = true)
    }

    fun copyMangas() {
        migrateMangas(replace = false)
    }

    fun cancelMigrate() {
        migrateJob?.cancel()
    }

    fun migrateNow(mangaId: Long, replace: Boolean) {
        migrateSelection(replace, onlyId = mangaId)
    }

    fun migrateMangas(replace: Boolean) {
        migrateSelection(replace)
    }

    private fun migrateSelection(replace: Boolean, onlyId: Long? = null) {
        if (migrateJob?.isCompleted == false) return
        migrateJob = viewModelScope.launchIO {
            val targets = items.associateWith { it.searchResult.value as? SearchResult.Success }
            val conflicts = findMigrationConflicts(
                targets.entries.associate { (item, target) -> item.manga.id to target?.manga?.id },
            )
            if (onlyId != null) {
                val (item, target) = targets.entries.firstOrNull { it.key.manga.id == onlyId } ?: return@launchIO
                migrateItem(item, target, replace, onlyId in conflicts)
                return@launchIO
            }

            state.update { it.copy(dialog = Dialog.Progress(0f)) }
            try {
                var failed = false
                targets.entries.forEachIndexed { index, (item, target) ->
                    if (!migrateItem(item, target, replace, item.manga.id in conflicts)) failed = true
                    state.update {
                        it.copy(dialog = Dialog.Progress((index + 1).toFloat() / targets.size))
                    }
                }
                if (!failed) navigateBack()
            } finally {
                state.update { it.copy(dialog = null) }
            }
        }
    }

    private suspend fun migrateItem(
        item: MigratingManga,
        target: SearchResult.Success?,
        replace: Boolean,
        destinationConflict: Boolean,
    ): Boolean {
        if (target == null) return true
        val selected = item.searchResult.value as? SearchResult.Success ?: return false
        if (selected.manga.id != target.manga.id) return false
        if (destinationConflict) {
            item.searchResult.compareAndSet(selected, selected.copy(migrationProblem = MigrationProblem.DestinationConflict))
            return false
        }
        val migrated = migrateManga(current = item.manga, target = selected.manga, replace = replace)
        if (migrated) {
            removeManga(item.manga.id)
        } else {
            item.searchResult.compareAndSet(selected, selected.copy(migrationProblem = MigrationProblem.TransferFailed))
        }
        return migrated
    }

    fun removeManga(mangaId: Long) {
        state.update { state ->
            val item = state.items.find { it.manga.id == mangaId } ?: return@update state
            item.migrationScope.cancel()
            state.copy(items = (state.items - item).toPersistentList())
        }
        updateMigrationProgress()
    }

    fun useMangaForMigration(mangaId: Long, targetMangaId: Long) {
        val item = items.find { it.manga.id == mangaId } ?: return
        viewModelScope.launchIO {
            item.searchResult.value = SearchResult.Searching
            updateMigrationProgress()
            val targetManga = getManga.await(targetMangaId)
            if (targetManga != null) {
                val successResult = targetManga.toSuccessSearchResult()
                item.searchResult.value = successResult
            } else {
                item.searchResult.value = SearchResult.NotFound
            }
            updateMigrationProgress()
        }
    }

    private suspend fun navigateBack() {
        navigateBackChannel.send(Unit)
    }

    private suspend fun Manga.toSuccessSearchResult(): SearchResult.Success {
        val chapterInfo = getChapterInfo(id)
        return SearchResult.Success(
            manga = this,
            chapterCount = chapterInfo.chapterCount,
            latestChapter = chapterInfo.latestChapter,
            source = sourceManager.getOrStub(source).getNameForMangaInfo(preferences),
        )
    }

    override fun onCleared() {
        super.onCleared()
        items.forEach {
            it.migrationScope.cancel()
        }
    }

    fun showMigrateDialog(copy: Boolean) {
        state.update { state ->
            state.copy(
                dialog = Dialog.Migrate(
                    copy = copy,
                    totalCount = items.size,
                    skippedCount = items.count {
                        it.searchResult.value == SearchResult.Searching ||
                            it.searchResult.value == SearchResult.NotFound
                    },
                ),
            )
        }
    }

    fun showExitDialog() {
        state.update {
            it.copy(dialog = Dialog.Exit)
        }
    }

    fun dismissDialog() {
        state.update { it.copy(dialog = null) }
    }

    data class ChapterInfo(
        val latestChapter: Double?,
        val chapterCount: Int,
    )

    sealed interface Dialog {
        data class Migrate(val copy: Boolean, val totalCount: Int, val skippedCount: Int) : Dialog
        data class Progress(@FloatRange(from = 0.0, to = 1.0) val progress: Float) : Dialog
        data object Exit : Dialog
    }

    data class State(
        val items: ImmutableList<MigratingManga> = persistentListOf(),
        val finishedCount: Int = 0,
        val migrationComplete: Boolean = false,
        val dialog: Dialog? = null,
    )
}
