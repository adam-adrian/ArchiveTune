/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.viewmodels

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import moe.rukamori.archivetune.constants.HideExplicitKey
import moe.rukamori.archivetune.constants.HideVideoKey
import moe.rukamori.archivetune.constants.SongSortType
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.db.entities.Song
import moe.rukamori.archivetune.di.CacheInvalidationSignal
import moe.rukamori.archivetune.di.DownloadCache
import moe.rukamori.archivetune.di.PlayerCache
import moe.rukamori.archivetune.di.resolveCachedSongTimestampMs
import moe.rukamori.archivetune.extensions.coalesceWithinWindow
import moe.rukamori.archivetune.extensions.filterExplicit
import moe.rukamori.archivetune.extensions.filterVideo
import moe.rukamori.archivetune.utils.dataStore
import timber.log.Timber
import javax.inject.Inject

@Immutable
data class CachedSongItem(
    val song: Song,
    val cachedAtMs: Long,
)

internal fun sortCachedSongItems(
    items: List<CachedSongItem>,
    sortType: SongSortType,
    sortDescending: Boolean,
): List<Song> =
    when (sortType) {
        SongSortType.CREATE_DATE -> items.sortedBy { it.cachedAtMs }
        SongSortType.NAME -> items.sortedBy { it.song.song.title }
        SongSortType.ARTIST -> items.sortedBy { entry -> entry.song.artists.joinToString(separator = "") { artist -> artist.name } }
        SongSortType.PLAY_TIME -> items.sortedBy { it.song.song.totalPlayTime }
    }.let { if (sortDescending) it.reversed() else it }.map { it.song }

internal data class CacheFilterPreferences(
    val hideExplicit: Boolean,
    val hideVideo: Boolean,
)

internal fun observeCacheRefreshTriggers(
    filterPreferences: Flow<CacheFilterPreferences>,
    cacheInvalidations: Flow<Unit>,
    debounceMs: Long,
): Flow<CacheFilterPreferences> =
    combine(
        filterPreferences.distinctUntilChanged(),
        cacheInvalidations
            .coalesceWithinWindow(debounceMs)
            .onStart { emit(Unit) },
    ) { filters, _ -> filters }

@HiltViewModel
class CachePlaylistViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val database: MusicDatabase,
        @PlayerCache private val playerCache: Cache,
        @DownloadCache private val downloadCache: Cache,
        private val cacheInvalidationSignal: CacheInvalidationSignal,
    ) : ViewModel() {
        private val _cachedSongs = MutableStateFlow<List<CachedSongItem>>(emptyList())
        val cachedSongs: StateFlow<List<CachedSongItem>> = _cachedSongs

        init {
            val filterPreferences =
                context.dataStore.data.map { prefs ->
                    CacheFilterPreferences(
                        hideExplicit = prefs[HideExplicitKey] ?: false,
                        hideVideo = prefs[HideVideoKey] ?: false,
                    )
                }
            viewModelScope.launch(Dispatchers.IO) {
                observeCacheRefreshTriggers(
                    filterPreferences = filterPreferences,
                    cacheInvalidations = cacheInvalidationSignal.invalidations,
                    debounceMs = CACHE_REFRESH_DEBOUNCE_MS,
                ).conflate()
                    .collect(::refreshCachedSongs)
            }
        }

        private suspend fun refreshCachedSongs(filters: CacheFilterPreferences) {
            val pureCacheIds =
                try {
                    playerCache.keys.toSet().subtract(downloadCache.keys.toSet())
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    return
                }

            val songs =
                pureCacheIds
                    .chunked(SONG_QUERY_BATCH_SIZE)
                    .flatMap { ids -> database.getSongsByIds(ids) }

            val completeSongs =
                songs
                    .filter { it.isFullyCached() }
                    .filterExplicit(filters.hideExplicit)
                    .filterVideo(filters.hideVideo)

            _cachedSongs.value =
                completeSongs
                    .map { song ->
                        CachedSongItem(
                            song = song,
                            cachedAtMs =
                                resolveCachedSongTimestampMs(
                                    cache = playerCache,
                                    songId = song.id,
                                    fallbackDateDownload = song.song.dateDownload,
                                ),
                        )
                    }.sortedByDescending { it.cachedAtMs }
        }

        fun removeSongFromCache(songId: String) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    playerCache.removeResource(songId)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (exception: Exception) {
                    Timber.w(exception, "Failed to remove cached song %s", songId)
                }
                cacheInvalidationSignal.notifyChanged()
            }
        }

        private fun Song.isFullyCached(): Boolean {
            val contentLength =
                runCatching {
                    ContentMetadata
                        .getContentLength(playerCache.getContentMetadata(id))
                        .takeIf { it > 0L }
                }.getOrNull()
                    ?: format?.takeIf { it.sourceId == null }?.contentLength?.takeIf { it > 0L }
                    ?: return false
            return runCatching { playerCache.isCached(id, 0L, contentLength) }.getOrDefault(false)
        }

        private companion object {
            const val SONG_QUERY_BATCH_SIZE = 500
            const val CACHE_REFRESH_DEBOUNCE_MS = 300L
        }
    }
