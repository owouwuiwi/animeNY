package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.util.size
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.LocalAnimeSource
import tachiyomi.source.local.io.ArchiveAnime
import tachiyomi.source.local.io.anime.LocalAnimeSourceFileSystem
import java.io.IOException
import java.util.UUID

/**
 * This class is used to manage episode downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new episodes or query
 * downloaded episodes.
 */
@Inject
@SingleIn(AppScope::class)
class AnimeDownloadManager(
    private val context: Context,
    private val storageManager: StorageManager,
    private val provider: AnimeDownloadProvider,
    private val cache: AnimeDownloadCache,
    private val getCategories: GetAnimeCategories,
    private val getAnime: GetAnime,
    private val getEpisode: GetEpisode,
    private val sourceManager: AnimeSourceManager,
    private val downloadPreferences: DownloadPreferences,
    private val downloader: AnimeDownloader,
    private val pendingDeleter: AnimeDownloadPendingDeleter,
) {

    private val scope = CoroutineScope(Dispatchers.IO)

    val isRunning: Boolean
        get() = downloader.isRunning

    val queueState
        get() = downloader.queueState

    // For use by DownloadService only
    suspend fun awaitQueueRestored() = downloader.awaitQueueRestored()

    fun downloaderStart() = downloader.start()
    fun downloaderStop(reason: String? = null) = downloader.stop(reason)
    fun pauseActiveDownloads() = downloader.pause()

    fun prepareDownloadFolder(anime: Anime, source: AnimeSource): String {
        return provider.getAnimeDir(anime.title, source).displayablePath
    }

    internal suspend fun prepareEpisodeImport(
        files: List<Uri>,
        episodes: List<Episode>,
        anime: Anime,
    ): List<EpisodeImportCandidate> = withContext(Dispatchers.IO) {
        val documents = files.distinct().map { uri ->
            val fileName = try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            } catch (e: SecurityException) {
                null
            }
            uri to fileName.orEmpty()
        }
        val matches = findImportEpisodes(documents.map { it.second }, episodes, anime.usesSeasonalEpisodeNumbers)
        documents.zip(matches) { (uri, name), episode -> EpisodeImportCandidate(uri, name, episode) }
    }

    internal suspend fun importEpisodeVideo(
        anime: Anime,
        source: AnimeSource,
        candidate: EpisodeImportCandidate,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val episodeId = candidate.episode?.id ?: return@withContext false
            val episode = getEpisode.await(episodeId) ?: return@withContext false
            downloader.awaitQueueRestored()
            if (episode.animeId != anime.id || getQueuedDownloadOrNull(episode.id) != null) return@withContext false
            val extension = candidate.fileName.importVideoExtension() ?: return@withContext false
            val animeDir = provider.getAnimeDir(anime.title, source)
            val alternatives = provider.getValidEpisodeDirNames(episode.name, episode.scanlator, episode.url)
            if (provider.findDownloadedEpisode(animeDir, alternatives) != null) return@withContext false

            val baseName = provider.getEpisodeDirName(episode.name, episode.scanlator, episode.url)
            val fileName = "$baseName.$extension"
            val temporaryName = "episode-import-${UUID.randomUUID()}.tmp"
            val temporary = animeDir.createFile(temporaryName) ?: return@withContext false
            try {
                val input = context.contentResolver.openInputStream(candidate.uri) ?: return@withContext false
                val length = input.use {
                    temporary.openOutputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var written = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val size = input.read(buffer)
                            if (size < 0) break
                            output.write(buffer, 0, size)
                            written += size
                        }
                        written
                    }
                }
                if (length == 0L) return@withContext false
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    val published = provider.commitEpisodeFile {
                        if (getQueuedDownloadOrNull(episode.id) != null ||
                            provider.findDownloadedEpisode(animeDir, alternatives) != null
                        ) {
                            return@commitEpisodeFile false
                        }
                        temporary.renameTo(fileName) || (
                            animeDir.findFile(temporaryName) == null &&
                                animeDir.findFile(fileName)?.length() == length
                            )
                    }
                    if (published) {
                        cache.addEpisode(baseName, animeDir, anime)
                        EpisodeLoader.invalidateCache(context, episode, source)
                        DiskUtil.createNoMediaFile(animeDir, context)
                    }
                    published
                }
            } catch (e: IOException) {
                logcat(LogPriority.WARN, e) { "Episode import failed" }
                false
            } catch (e: SecurityException) {
                logcat(LogPriority.WARN, e) { "Episode import permission unavailable" }
                false
            } finally {
                animeDir.findFile(temporaryName)?.delete()
            }
        }

    val isDownloaderRunning
        get() = AnimeDownloadJob.isRunningFlow(context)

    /**
     * Tells the downloader to begin downloads.
     */
    fun startDownloads() {
        if (downloader.isRunning) return
        AnimeDownloadJob.start(context)
    }

    /**
     * Tells the downloader to pause downloads.
     */
    fun pauseDownloads() {
        AnimeDownloadJob.stop(context)
        downloader.stop()
    }

    /**
     * Empties the download queue.
     */
    fun clearQueue() {
        AnimeDownloadJob.stop(context)
        downloader.clearQueue()
        downloader.stop()
    }

    /**
     * Returns the download from queue if the episode is queued for download
     * else it will return null which means that the episode is not queued for download
     *
     * @param episodeId the episode to check.
     */
    fun getQueuedDownloadOrNull(episodeId: Long): AnimeDownload? {
        return queueState.value.find { it.episode.id == episodeId }
    }

    suspend fun startDownloadNow(episodeId: Long) {
        val existingDownload = getQueuedDownloadOrNull(episodeId)
        // If not in queue try to start a new download
        val toAdd = existingDownload ?: downloadFromEpisodeId(episodeId) ?: return
        queueState.value.toMutableList().apply {
            existingDownload?.let { remove(it) }
            add(0, toAdd)
            reorderQueue(this)
        }
        startDownloads()
    }

    private suspend fun downloadFromEpisodeId(episodeId: Long): AnimeDownload? {
        val episode = getEpisode.await(episodeId) ?: return null
        val anime = getAnime.await(episode.animeId) ?: return null
        val source = sourceManager.get(anime.source) as? AnimeHttpSource ?: return null

        return AnimeDownload(source, anime, episode)
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<AnimeDownload>) {
        downloader.updateQueue(downloads)
    }

    /**
     * Tells the downloader to enqueue the given list of episodes.
     *
     * @param anime the anime of the episodes.
     * @param episodes the list of episodes to enqueue.
     * @param autoStart whether to start the downloader after enqueuing the episodes.
     * @param alt whether to use the alternative downloader
     */
    fun downloadEpisodes(
        anime: Anime,
        episodes: List<Episode>,
        autoStart: Boolean = true,
        alt: Boolean = false,
        video: Video? = null,
    ) {
        val filteredEpisodes = getEpisodesToDownload(episodes)
        downloader.queueEpisodes(anime, filteredEpisodes, autoStart, alt, video)
    }

    /**
     * Tells the downloader to enqueue the given list of downloads at the start of the queue.
     *
     * @param downloads the list of downloads to enqueue.
     */
    fun addDownloadsToStartOfQueue(downloads: List<AnimeDownload>) {
        if (downloads.isEmpty()) return
        queueState.value.toMutableList().apply {
            addAll(0, downloads)
            reorderQueue(this)
        }
        startDownloads()
    }

    /**
     * Builds the page list of a downloaded episode.
     *
     * @param source the source of the episode.
     * @param anime the anime of the episode.
     * @param episode the downloaded episode.
     * @return an observable containing the list of pages from the episode.
     */
    fun buildVideo(source: AnimeSource, anime: Anime, episode: Episode): Video {
        val episodeDir =
            provider.findEpisodeDir(episode.name, episode.scanlator, episode.url, anime.title, source)
        val file = if (episodeDir?.isFile == true) {
            episodeDir
        } else {
            episodeDir?.listFiles()?.firstOrNull { "video" in it.type.orEmpty() }
        } ?: throw Exception(context.stringResource(AYMR.strings.video_list_empty_error))

        return Video(
            videoUrl = file.uri.toString(),
            videoTitle = "download: " + file.uri.toString(),
            initialized = true,
        ).apply { status = Video.State.READY }
    }

    /**
     * Returns true if the episode is downloaded.
     *
     * @param episodeName the name of the episode to query.
     * @param episodeScanlator scanlator of the episode to query
     * @param animeTitle the title of the anime to query.
     * @param sourceId the id of the source of the episode.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isEpisodeDownloaded(
        episodeName: String,
        episodeScanlator: String?,
        episodeUrl: String,
        animeTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
    ): Boolean {
        return cache.isEpisodeDownloaded(
            episodeName,
            episodeScanlator,
            episodeUrl,
            animeTitle,
            sourceId,
            skipCache,
        )
    }

    /**
     * Returns the amount of downloaded episodes.
     */
    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    /**
     * Returns the amount of downloaded/local episodes for an anime.
     *
     * @param anime the anime to check.
     */
    fun getDownloadCount(anime: Anime): Int {
        return if (anime.source == LocalAnimeSource.ID) {
            LocalAnimeSourceFileSystem(storageManager).getFilesInAnimeDirectory(anime.url)
                .count { ArchiveAnime.isSupported(it) }
        } else {
            cache.getDownloadCount(anime)
        }
    }

    /**
     * Returns the size of downloaded episodes.
     */
    fun getDownloadSize(): Long {
        return cache.getTotalDownloadSize()
    }

    /**
     * Returns the size of downloaded/local episodes for an anime.
     *
     * @param anime the anime to check.
     */
    fun getDownloadSize(anime: Anime): Long {
        return if (anime.source == LocalAnimeSource.ID) {
            LocalAnimeSourceFileSystem(storageManager).getAnimeDirectory(anime.url)
                ?.size() ?: 0L
        } else {
            cache.getDownloadSize(anime)
        }
    }

    fun cancelQueuedDownloads(downloads: List<AnimeDownload>) {
        removeFromDownloadQueue(downloads.map { it.episode })
    }

    /**
     * Deletes the directories of a list of downloaded episodes.
     *
     * @param episodes the list of episodes to delete.
     * @param anime the anime of the episodes.
     * @param source the source of the episodes.
     */
    fun deleteEpisodes(episodes: List<Episode>, anime: Anime, source: AnimeSource) {
        scope.launchIO {
            val filteredEpisodes = getEpisodesToDelete(episodes, anime)
            if (filteredEpisodes.isEmpty()) {
                return@launchIO
            }

            removeFromDownloadQueue(filteredEpisodes)
            val (animeDir, episodeDirs) = provider.findEpisodeDirs(
                filteredEpisodes,
                anime,
                source,
            )
            episodeDirs.forEach { it.delete() }
            cache.removeEpisodes(filteredEpisodes, anime)

            // Delete anime directory if empty
            if (animeDir?.listFiles()?.isEmpty() == true) {
                deleteAnime(anime, source, removeQueued = false)
            }
        }
    }

    /**
     * Deletes the directory of a downloaded anime.
     *
     * @param anime the anime to delete.
     * @param source the source of the anime.
     * @param removeQueued whether to also remove queued downloads.
     */
    fun deleteAnime(anime: Anime, source: AnimeSource, removeQueued: Boolean = true) {
        scope.launchIO {
            if (removeQueued) {
                downloader.removeFromQueue(anime)
            }
            provider.findAnimeDir(anime.title, source)?.delete()
            cache.removeAnime(anime)
            // Delete source directory if empty
            val sourceDir = provider.findSourceDir(source)
            if (sourceDir?.listFiles()?.isEmpty() == true) {
                sourceDir.delete()
                cache.removeSource(source)
            }
        }
    }

    private fun removeFromDownloadQueue(episodes: List<Episode>) {
        val wasRunning = downloader.isRunning
        if (wasRunning) {
            downloader.pause()
        }

        downloader.removeFromQueue(episodes)

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                downloader.stop()
            } else if (queueState.value.isNotEmpty()) {
                downloader.start()
            }
        }
    }

    /**
     * Adds a list of episodes to be deleted later.
     *
     * @param episodes the list of episodes to delete.
     * @param anime the anime of the episodes.
     */
    suspend fun enqueueEpisodesToDelete(episodes: List<Episode>, anime: Anime) {
        pendingDeleter.addEpisodes(getEpisodesToDelete(episodes, anime), anime)
    }

    /**
     * Triggers the execution of the deletion of pending episodes.
     */
    fun deletePendingEpisodes() {
        val pendingEpisodes = pendingDeleter.getPendingEpisodes()
        for ((anime, episodes) in pendingEpisodes) {
            val source = sourceManager.get(anime.source) ?: continue
            deleteEpisodes(episodes, anime, source)
        }
    }

    /**
     * Renames source download folder
     *
     * @param oldSource the old source.
     * @param newSource the new source.
     */
    fun renameSource(oldSource: AnimeSource, newSource: AnimeSource) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + AnimeDownloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
                return
            }
        }

        if (!oldFolder.renameTo(newName)) {
            logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
        }
    }

    suspend fun renameAnime(anime: Anime, newTitle: String) {
        val source = sourceManager.getOrStub(anime.source)
        val oldFolder = provider.findAnimeDir(anime.title, source) ?: return
        val newName = provider.getAnimeDirName(newTitle)

        if (oldFolder.name == newName) return

        downloader.removeFromQueue(anime)

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + AnimeDownloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename anime download folder: ${oldFolder.name}" }
                return
            }
        }

        if (oldFolder.renameTo(newName)) {
            cache.renameAnime(anime, oldFolder, newTitle)
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename anime download folder: ${oldFolder.name}" }
        }
    }

    /**
     * Renames an already downloaded episode
     *
     * @param source the source of the anime.
     * @param anime the anime of the episode.
     * @param oldEpisode the existing episode with the old name.
     * @param newEpisode the target episode with the new name.
     */
    suspend fun renameEpisode(source: AnimeSource, anime: Anime, oldEpisode: Episode, newEpisode: Episode) {
        withContext(Dispatchers.IO) {
            val oldNames = provider.getValidEpisodeDirNames(oldEpisode.name, oldEpisode.scanlator, oldEpisode.url)
            val newNames = provider.getValidEpisodeDirNames(newEpisode.name, newEpisode.scanlator, newEpisode.url)
            val newName = provider.getEpisodeDirName(newEpisode.name, newEpisode.scanlator, newEpisode.url)

            val (animeDir, oldName) = provider.commitEpisodeFile {
                val directory = provider.findAnimeDir(anime.title, source) ?: return@commitEpisodeFile null
                val oldFile = provider.findDownloadedEpisode(directory, oldNames) ?: return@commitEpisodeFile null
                if (provider.findDownloadedEpisode(directory, newNames) != null) return@commitEpisodeFile null

                val previousName = if (oldFile.isFile) oldFile.nameWithoutExtension else oldFile.name
                val moved = try {
                    oldFile.renameDownloadedEpisode(newName)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logcat(LogPriority.ERROR, e) { "Could not move downloaded episode" }
                    false
                }
                if (moved) {
                    directory to previousName
                } else {
                    logcat(LogPriority.ERROR) { "Could not rename downloaded episode: ${oldNames.joinToString()}" }
                    null
                }
            } ?: return@withContext

            cache.addEpisode(newName, animeDir, anime, previousName = oldName)
        }
    }

    private suspend fun getEpisodesToDelete(episodes: List<Episode>, anime: Anime): List<Episode> {
        // Retrieve the categories that are set to exclude from being deleted on read
        val categoriesToExclude =
            downloadPreferences.removeExcludeAnimeCategories.get().map(String::toLong)

        val categoriesForAnime = getCategories.await(anime.id)
            .map { it.id }
            .ifEmpty { listOf(0) }
        val filteredCategoryAnime = if (categoriesForAnime.intersect(categoriesToExclude).isNotEmpty()) {
            episodes.filterNot { it.seen }
        } else {
            episodes
        }

        return if (!downloadPreferences.removeBookmarkedChapters.get()) {
            filteredCategoryAnime.filterNot { it.bookmark }
        } else {
            filteredCategoryAnime
        }
    }

    private fun getEpisodesToDownload(episodes: List<Episode>): List<Episode> {
        return if (!downloadPreferences.downloadFillermarkedItems.get()) {
            episodes.filterNot { it.fillermark }
        } else {
            episodes
        }
    }

    fun statusFlow(): Flow<AnimeDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == AnimeDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }

    fun progressFlow(): Flow<AnimeDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == AnimeDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }
}
