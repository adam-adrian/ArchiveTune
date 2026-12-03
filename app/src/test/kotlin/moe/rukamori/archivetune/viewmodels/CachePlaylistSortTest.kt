/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.viewmodels

import moe.rukamori.archivetune.constants.SongSortType
import moe.rukamori.archivetune.db.entities.ArtistEntity
import moe.rukamori.archivetune.db.entities.Song
import moe.rukamori.archivetune.db.entities.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class CachePlaylistSortTest {
    private fun cachedItem(
        id: String,
        title: String,
        artistName: String,
        playTimeMs: Long,
        dateDownload: LocalDateTime,
        cachedAtMs: Long,
    ): CachedSongItem =
        CachedSongItem(
            song =
                Song(
                    song =
                        SongEntity(
                            id = id,
                            title = title,
                            totalPlayTime = playTimeMs,
                            dateDownload = dateDownload,
                        ),
                    artists = listOf(ArtistEntity(id = "art-$id", name = artistName)),
                ),
            cachedAtMs = cachedAtMs,
        )

    private val oldDbNewlyCached =
        cachedItem(
            id = "old-db-new-cache",
            title = "Beta Track",
            artistName = "Charlie",
            playTimeMs = 120_000L,
            dateDownload = LocalDateTime.of(2025, 1, 1, 10, 0),
            cachedAtMs = 3_000L,
        )

    private val newDbOldCache =
        cachedItem(
            id = "new-db-old-cache",
            title = "Alpha Track",
            artistName = "Alice",
            playTimeMs = 300_000L,
            dateDownload = LocalDateTime.of(2026, 12, 1, 10, 0),
            cachedAtMs = 1_000L,
        )

    private val midCache =
        cachedItem(
            id = "mid-cache",
            title = "Gamma Track",
            artistName = "Bob",
            playTimeMs = 50_000L,
            dateDownload = LocalDateTime.of(2026, 6, 1, 10, 0),
            cachedAtMs = 2_000L,
        )

    private val sampleItems = listOf(newDbOldCache, midCache, oldDbNewlyCached)

    @Test
    fun sortByCreateDateUsesCachedCompletionTimestampInsteadOfDatabaseDateDownload() {
        val descIds = sortCachedSongItems(sampleItems, SongSortType.CREATE_DATE, sortDescending = true).map { it.id }
        assertEquals(listOf("old-db-new-cache", "mid-cache", "new-db-old-cache"), descIds)

        val ascIds = sortCachedSongItems(sampleItems, SongSortType.CREATE_DATE, sortDescending = false).map { it.id }
        assertEquals(listOf("new-db-old-cache", "mid-cache", "old-db-new-cache"), ascIds)
    }

    @Test
    fun sortByNameArtistAndPlayTimeRespectDescendingFlag() {
        assertEquals(
            listOf("new-db-old-cache", "old-db-new-cache", "mid-cache"),
            sortCachedSongItems(sampleItems, SongSortType.NAME, sortDescending = false).map { it.id },
        )
        assertEquals(
            listOf("mid-cache", "old-db-new-cache", "new-db-old-cache"),
            sortCachedSongItems(sampleItems, SongSortType.NAME, sortDescending = true).map { it.id },
        )

        assertEquals(
            listOf("new-db-old-cache", "mid-cache", "old-db-new-cache"),
            sortCachedSongItems(sampleItems, SongSortType.ARTIST, sortDescending = false).map { it.id },
        )
        assertEquals(
            listOf("old-db-new-cache", "mid-cache", "new-db-old-cache"),
            sortCachedSongItems(sampleItems, SongSortType.ARTIST, sortDescending = true).map { it.id },
        )

        assertEquals(
            listOf("mid-cache", "old-db-new-cache", "new-db-old-cache"),
            sortCachedSongItems(sampleItems, SongSortType.PLAY_TIME, sortDescending = false).map { it.id },
        )
        assertEquals(
            listOf("new-db-old-cache", "old-db-new-cache", "mid-cache"),
            sortCachedSongItems(sampleItems, SongSortType.PLAY_TIME, sortDescending = true).map { it.id },
        )
    }
}
