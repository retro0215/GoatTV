@file:OptIn(ExperimentalCoroutinesApi::class)

package tv.own.owntv.features.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.DownloadDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.download.DownloadManager
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.OwnTVPlayer

/** Phase 12 — lists the active profile's downloads and plays completed ones from local storage. */
class DownloadsViewModel(
    private val downloadDao: DownloadDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val categoryDao: tv.own.owntv.core.database.dao.CategoryDao,
    private val profileDao: tv.own.owntv.core.database.dao.ProfileDao,
    private val sourceDao: tv.own.owntv.core.database.dao.SourceDao,
    private val customize: CustomizationStore,
    private val settings: SettingsRepository,
    private val downloadManager: DownloadManager,
    val player: OwnTVPlayer,
    private val externalPlayerLauncher: tv.own.owntv.core.player.ExternalPlayerLauncher,
    private val subtitleController: tv.own.owntv.core.subtitles.SubtitleController,
    private val metadata: tv.own.owntv.core.metadata.MetadataRepository,
    private val transitions: tv.own.owntv.core.profiles.ProfileTransitions = tv.own.owntv.core.profiles.ProfileTransitions(),
) : ViewModel() {

    /**
     * The profile's downloads, minus rows whose movie/series the user has hidden — a hidden title
     * disappears everywhere, Downloads included. The file stays on disk and the row reappears on
     * unhide (Settings → Customize Category). Downloads whose source item no longer exists (deleted
     * playlist / re-sync id churn) are kept — they can't be resolved to a hide key.
     */
    val downloads: StateFlow<List<DownloadEntity>> = settings.activeProfileId.distinctUntilChanged()
        .currentOnly(owner = { it }, none = emptyList()) { pid ->
            if (pid < 0) {
                flowOf(emptyList())
            } else {
                combine(
                downloadDao.observeForProfile(pid),
                customize.observe(pid, MediaType.MOVIE),
                customize.observe(pid, MediaType.SERIES),
                profileDao.observeById(pid),
            ) { list, custMovie, custSeries, profile ->
                val isKids = profile?.isKids != false
                // 6B (DOWNLOADS-ACCESS-001): a download is listed only when it may also play: hidden titles, hidden
                // categories, Kids rules and the playlist's assignment, the same rules as Movies and Series.
                list.filterNot { isHidden(it, custMovie, custSeries, isKids) }.filter { isDownloadAllowed(it, pid) }
                }
            }
        }
        .stateIn(viewModelScope, whileProfileShown(settings.activeProfileId), emptyList())

    private suspend fun isHidden(
        d: DownloadEntity,
        custMovie: SectionCustomizations,
        custSeries: SectionCustomizations,
        isKidsProfile: Boolean,
    ): Boolean = when (d.mediaType) {
        MediaType.MOVIE -> movieDao.getById(d.itemId)?.let { movie ->
            CustomizeKeys.movie(movie) in custMovie.hiddenItems ||
                (isKidsProfile && tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(movie.categoryId?.let { categoryDao.getById(it)?.name }))
        } ?: isKidsProfile
        MediaType.EPISODE -> seriesDao.getEpisodeById(d.itemId)
            ?.let { ep -> seriesDao.getSeriesById(ep.seriesId) }
            ?.let { series ->
                CustomizeKeys.series(series) in custSeries.hiddenItems ||
                    (isKidsProfile && tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(series.categoryId?.let { categoryDao.getById(it)?.name }))
            } ?: isKidsProfile
        else -> false
    }

    /** Free/total space on the download volume — recomputed whenever the download list changes. */
    val storage: StateFlow<tv.own.owntv.core.download.DownloadStorageInfo?> = downloads
        .mapLatest { downloadManager.storageInfo() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _lastPlayedId = MutableStateFlow<Long?>(null)
    val lastPlayedId: StateFlow<Long?> = _lastPlayedId.asStateFlow()

    /** "External player" for downloadable content — the screen must NOT open the fullscreen in-app player
     *  when on (mounting it spins up an mpv instance even though play() branched to the external app).
     *  The list mixes movies and episodes, so this is true when EITHER section is set to play externally;
     *  [play] then re-checks the individual download's own section before branching. */
    val externalPlayerOn: StateFlow<Boolean> =
        kotlinx.coroutines.flow.combine(settings.externalPlayerMovies, settings.externalPlayerSeries) { m, s -> m || s }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Phase B: always play this download in an external player, regardless of the global toggle. */
    fun playExternal(download: DownloadEntity) {
        val path = download.filePath ?: return
        val epoch = transitions.epoch
        viewModelScope.launch {
            val pid = settings.activeProfileId.first()
            if (!isDownloadAllowed(download, pid)) return@launch
            if (epoch != transitions.epoch) return@launch // the profile changed during the check
            _lastPlayedId.value = download.id
            externalPlayerLauncher.launch(path, download.title)
        }
    }

    /** Play a completed download from its local file. */
    fun play(download: DownloadEntity) {
        val path = download.filePath ?: return
        _lastPlayedId.value = download.id
        val epoch = transitions.epoch
        viewModelScope.launch {
            // External player (global toggle): share the downloaded file with an external app via its
            // FileProvider URI. Otherwise play it in the built-in player.
            val pid = settings.activeProfileId.first()
            if (!isDownloadAllowed(download, pid)) return@launch
            val playOutside = settings.externalPlayerFor(download.mediaType).first()
            if (epoch != transitions.epoch) return@launch // the profile changed during the checks
            if (playOutside) {
                externalPlayerLauncher.launch(path, download.title)
                return@launch
            }
            player.play(path, title = download.title, isLive = false)
            setSubtitleContext(download, path)
            if (epoch != transitions.epoch) subtitleController.clear()
        }
    }

    /**
     * Downloaded movies/episodes get the same external-subtitle experience as streams (subtitle plan
     * §3.3): previously downloaded subs re-list offline (§9), local files attach, and a new search —
     * when online — carries the optional moviehash enhancer via [localPath]. Best-effort: a download
     * whose source item was deleted just plays without a subtitle context, as before.
     */
    /**
     * Phase 10O Stage 6B (DOWNLOADS-ACCESS-001): the same final check as every Movies/Series playback path
     * ([tv.own.owntv.core.content.VodPlaybackAccess]: hidden titles and categories, Kids rules, the playlist assigned to
     * the profile, fail closed), plus the download belonging to [profileId]. Before, only the Kids adult rule was
     * asked, so a title whose category was hidden since, or from a playlist no longer assigned, still played. A
     * download whose catalogue row is gone plays on a non-Kids profile only, as before.
     */
    private suspend fun isDownloadAllowed(download: DownloadEntity, profileId: Long): Boolean {
        if (download.profileId != profileId) return false
        return when (download.mediaType) {
            MediaType.MOVIE -> movieDao.getById(download.itemId)?.let { playbackAccess.authorizeMovie(it) == profileId }
                ?: notKids(profileId)
            MediaType.EPISODE -> seriesDao.getEpisodeById(download.itemId)
                ?.let { seriesDao.getSeriesById(it.seriesId) }
                ?.let { playbackAccess.authorizeSeries(it) == profileId }
                ?: notKids(profileId)
            else -> true
        }
    }

    private suspend fun notKids(profileId: Long): Boolean = profileDao.getById(profileId)?.let { !it.isKids } ?: false

    private val playbackAccess = tv.own.owntv.core.content.VodPlaybackAccess(
        settings, profileDao, sourceDao, tv.own.owntv.features.home.HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao),
    )

    private suspend fun setSubtitleContext(download: DownloadEntity, localPath: String) {
        val pid = settings.activeProfileId.first()
        runCatching {
            when (download.mediaType) {
                MediaType.MOVIE -> movieDao.getById(download.itemId)?.let { movie ->
                    val tmdbId = runCatching { metadata.resolveMovie(movie)?.tmdbId?.toLong() }.getOrNull()
                    subtitleController.setMovie(pid, movie, tmdbId, localFilePath = localPath)
                } ?: subtitleController.clear()
                MediaType.EPISODE -> {
                    val ep = seriesDao.getEpisodeById(download.itemId)
                    val show = ep?.let { seriesDao.getSeriesById(it.seriesId) }
                    if (ep != null && show != null) {
                        val parentTmdbId = runCatching { metadata.resolveSeries(show)?.tmdbId?.toLong() }.getOrNull()
                        subtitleController.setEpisode(pid, show, ep, parentTmdbId, localFilePath = localPath)
                    } else subtitleController.clear()
                }
                else -> subtitleController.clear()
            }
        }
    }

    fun retry(download: DownloadEntity) = downloadManager.retry(download)

    /** BUG-044: downloads that stopped because the storage is full. */
    val storageFailures: kotlinx.coroutines.flow.StateFlow<Set<Long>> get() = downloadManager.storageFailures
    fun pause(download: DownloadEntity) = downloadManager.pause(download)
    fun resume(download: DownloadEntity) = downloadManager.resume(download)
    fun delete(download: DownloadEntity) = downloadManager.delete(download)
}
