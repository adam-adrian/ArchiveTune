/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.playback

import androidx.media3.common.util.UnstableApi
import moe.rukamori.archivetune.cache.FakeCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class PlayerCacheDuplicateEvictorTest {
    @Test
    fun evictsImmediatelyWhenIdle() {
        val playerCache = FakeCache().apply { putSpan(SONG_A, 0L, 1_000L) }
        val completedIds = mutableSetOf(SONG_A)
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { evictor.evictIfEligible(it) },
            )

        evictor.onDownloadCompleted(SONG_A)

        assertTrue(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertEquals(listOf(SONG_A), playerCache.removedResources)
    }

    @Test
    fun skipsRemoveResourceWhenPlayerCacheHasNoSpans() {
        val playerCache = FakeCache()
        val completedIds = mutableSetOf(SONG_A)
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { evictor.evictIfEligible(it) },
            )

        evictor.onDownloadCompleted(SONG_A)

        assertTrue(playerCache.removedResources.isEmpty())
    }

    @Test
    fun defersEvictionWhileActivelyPlayingAndEvictsOnTrackTransition() {
        val playerCache = FakeCache().apply { putSpan(SONG_A, 0L, 1_000L) }
        val completedIds = mutableSetOf(SONG_A)
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { evictor.evictIfEligible(it) },
            )

        evictor.setActivePlaybackMediaId(SONG_A)
        evictor.onDownloadCompleted(SONG_A)

        assertFalse(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertTrue(playerCache.removedResources.isEmpty())

        evictor.setActivePlaybackMediaId(SONG_B)

        assertTrue(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertEquals(listOf(SONG_A), playerCache.removedResources)
    }

    @Test
    fun evictsPendingEntryWhenPlaybackStops() {
        val playerCache = FakeCache().apply { putSpan(SONG_A, 0L, 1_000L) }
        val completedIds = mutableSetOf(SONG_A)
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { evictor.evictIfEligible(it) },
            )

        evictor.setActivePlaybackMediaId(SONG_A)
        evictor.onDownloadCompleted(SONG_A)
        assertTrue(playerCache.removedResources.isEmpty())

        evictor.setActivePlaybackMediaId(null)

        assertTrue(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertEquals(listOf(SONG_A), playerCache.removedResources)
    }

    @Test
    fun skipsDeferredEvictionIfDownloadWasRemovedBeforeTransition() {
        val playerCache =
            FakeCache().apply {
                putSpan(SONG_A, 0L, 1_000L)
                putSpan(SONG_B, 0L, 1_000L)
            }
        val completedIds = mutableSetOf(SONG_A, SONG_B)
        val scheduled = mutableListOf<String>()
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = {
                    scheduled += it
                    evictor.evictIfEligible(it)
                },
            )

        evictor.setActivePlaybackMediaId(SONG_A)
        evictor.onDownloadCompleted(SONG_A)
        completedIds.remove(SONG_A)
        evictor.onDownloadRemoved(SONG_A)
        evictor.setActivePlaybackMediaId(SONG_B)

        // Also cover case where state flips out of COMPLETED without explicit onDownloadRemoved
        evictor.onDownloadCompleted(SONG_B)
        completedIds.remove(SONG_B)
        evictor.setActivePlaybackMediaId(null)

        assertFalse(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertFalse(playerCache.getCachedSpans(SONG_B).isEmpty())
        assertTrue(playerCache.removedResources.isEmpty())
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun defersWhenPlaybackStartsBetweenSchedulingAndAsyncExecution() {
        val playerCache = FakeCache().apply { putSpan(SONG_A, 0L, 1_000L) }
        val completedIds = mutableSetOf(SONG_A)
        val queued = mutableListOf<String>()
        val evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { queued += it },
            )

        evictor.onDownloadCompleted(SONG_A)
        assertEquals(listOf(SONG_A), queued)

        // Playback begins before the queued coroutine executes evictIfEligible
        evictor.setActivePlaybackMediaId(SONG_A)
        assertFalse(evictor.evictIfEligible(SONG_A))
        assertFalse(playerCache.getCachedSpans(SONG_A).isEmpty())

        // Transitioning away re-schedules and executes eviction
        queued.clear()
        evictor.setActivePlaybackMediaId(null)
        assertEquals(listOf(SONG_A), queued)
        assertTrue(evictor.evictIfEligible(SONG_A))
        assertTrue(playerCache.getCachedSpans(SONG_A).isEmpty())
    }

    @Test
    fun catchesRemoveResourceExceptionsSafely() {
        val failure = IllegalStateException("cache I/O error")
        var reportedError: Throwable? = null
        val playerCache =
            object : FakeCache() {
                override fun removeResource(key: String) {
                    throw failure
                }
            }.apply { putSpan(SONG_A, 0L, 1_000L) }

        val evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { true },
                scheduleEviction = {},
                onEvictionFailure = { _, throwable -> reportedError = throwable },
            )

        assertFalse(evictor.evictIfEligible(SONG_A))
        assertEquals(failure, reportedError)
    }

    @Test
    fun protectsMultipleActivePlaybackIdsAndEvictsAsEachLeavesActiveSet() {
        val playerCache =
            FakeCache().apply {
                putSpan(SONG_A, 0L, 1_000L)
                putSpan(SONG_B, 0L, 1_000L)
            }
        val completedIds = mutableSetOf(SONG_A, SONG_B)
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { evictor.evictIfEligible(it) },
            )

        evictor.setActivePlaybackMediaIds(setOf(SONG_A, SONG_B))
        evictor.onDownloadCompleted(SONG_A)
        evictor.onDownloadCompleted(SONG_B)

        assertFalse(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertFalse(playerCache.getCachedSpans(SONG_B).isEmpty())
        assertTrue(playerCache.removedResources.isEmpty())

        evictor.setActivePlaybackMediaIds(setOf(SONG_B))
        assertTrue(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertFalse(playerCache.getCachedSpans(SONG_B).isEmpty())

        evictor.setActivePlaybackMediaIds(emptySet())
        assertTrue(playerCache.getCachedSpans(SONG_B).isEmpty())
        assertEquals(listOf(SONG_A, SONG_B), playerCache.removedResources)
    }

    @Test
    fun rechecksActivePlaybackBeforeRemovingResource() {
        lateinit var evictor: PlayerCacheDuplicateEvictor
        val completedIds = mutableSetOf(SONG_A)
        var simulatedRace = false
        val playerCache =
            object : FakeCache() {
                override fun getCachedSpans(key: String) =
                    super.getCachedSpans(key).also {
                        if (key == SONG_A && !simulatedRace) {
                            simulatedRace = true
                            evictor.setActivePlaybackMediaId(SONG_A)
                        }
                    }
            }.apply { putSpan(SONG_A, 0L, 1_000L) }
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { evictor.evictIfEligible(it) },
            )

        assertFalse(evictor.evictIfEligible(SONG_A))
        assertTrue(playerCache.removedResources.isEmpty())
        assertFalse(playerCache.getCachedSpans(SONG_A).isEmpty())

        evictor.setActivePlaybackMediaId(SONG_B)
        assertEquals(listOf(SONG_A), playerCache.removedResources)
    }

    @Test
    fun evictsProgressiveAndSegmentedModuleCacheEntriesAlongWithMediaIdWithoutTouchingOtherModules() {
        val moduleRoot = "module:track01"
        val similarModule = "module:track019:seg-0"
        val otherModule = "module:other02"

        val playerCache =
            FakeCache().apply {
                putSpan(SONG_A, 0L, 500L)
                putSpan(moduleRoot, 0L, 1_000L)
                putSpan("$moduleRoot:manifest", 0L, 120L)
                putSpan("$moduleRoot:manifest:m1", 0L, 140L)
                putSpan("$moduleRoot:seg-0", 0L, 300L)
                putSpan(similarModule, 0L, 200L)
                putSpan(otherModule, 0L, 250L)
            }
        val evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it == SONG_A },
                scheduleEviction = {},
            )

        assertTrue(evictor.evictIfEligible(SONG_A, extraCacheKeys = setOf(moduleRoot)))

        assertTrue(playerCache.getCachedSpans(SONG_A).isEmpty())
        assertTrue(playerCache.getCachedSpans(moduleRoot).isEmpty())
        assertTrue(playerCache.getCachedSpans("$moduleRoot:manifest").isEmpty())
        assertTrue(playerCache.getCachedSpans("$moduleRoot:manifest:m1").isEmpty())
        assertTrue(playerCache.getCachedSpans("$moduleRoot:seg-0").isEmpty())
        assertFalse(playerCache.getCachedSpans(similarModule).isEmpty())
        assertFalse(playerCache.getCachedSpans(otherModule).isEmpty())
    }

    @Test
    fun defersModuleKeyEvictionWhileActiveInPlaybackOrCrossfadeUntilCleared() {
        val moduleA = "module:a1"
        val moduleB = "module:b2"
        val playerCache =
            FakeCache().apply {
                putSpan(moduleA, 0L, 1_000L)
                putSpan("$moduleA:seg-0", 0L, 400L)
                putSpan(moduleB, 0L, 1_000L)
            }
        val extraByMediaId =
            mapOf(
                SONG_A to setOf(moduleA),
                SONG_B to setOf(moduleB),
            )
        val completedIds = mutableSetOf(SONG_A, SONG_B)
        lateinit var evictor: PlayerCacheDuplicateEvictor
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it in completedIds },
                scheduleEviction = { id -> evictor.evictIfEligible(id, extraByMediaId[id].orEmpty()) },
            )

        evictor.setActivePlaybackMediaIds(setOf(SONG_A, SONG_B))
        evictor.onDownloadCompleted(SONG_A)
        evictor.onDownloadCompleted(SONG_B)

        assertFalse(playerCache.getCachedSpans(moduleA).isEmpty())
        assertFalse(playerCache.getCachedSpans("$moduleA:seg-0").isEmpty())
        assertFalse(playerCache.getCachedSpans(moduleB).isEmpty())

        evictor.setActivePlaybackMediaIds(setOf(SONG_B))
        assertTrue(playerCache.getCachedSpans(moduleA).isEmpty())
        assertTrue(playerCache.getCachedSpans("$moduleA:seg-0").isEmpty())
        assertFalse(playerCache.getCachedSpans(moduleB).isEmpty())

        evictor.setActivePlaybackMediaIds(emptySet())
        assertTrue(playerCache.getCachedSpans(moduleB).isEmpty())
    }

    @Test
    fun stopsMultiSegmentEvictionMidLoopIfPlaybackResumesAndRequeuesPendingId() {
        val moduleA = "module:multi"
        lateinit var evictor: PlayerCacheDuplicateEvictor
        val playerCache =
            object : FakeCache() {
                override fun removeResource(key: String) {
                    super.removeResource(key)
                    if (key == "$moduleA:manifest") {
                        evictor.setActivePlaybackMediaId(SONG_A)
                    }
                }
            }.apply {
                putSpan("$moduleA:manifest", 0L, 120L)
                putSpan("$moduleA:seg-0", 0L, 400L)
                putSpan("$moduleA:seg-1", 0L, 400L)
            }
        evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it == SONG_A },
                scheduleEviction = { id -> evictor.evictIfEligible(id, setOf(moduleA)) },
            )

        assertTrue(evictor.evictIfEligible(SONG_A, extraCacheKeys = setOf(moduleA)))
        assertTrue(playerCache.getCachedSpans("$moduleA:manifest").isEmpty())
        assertFalse(playerCache.getCachedSpans("$moduleA:seg-0").isEmpty())
        assertFalse(playerCache.getCachedSpans("$moduleA:seg-1").isEmpty())

        // Clearing active playback drains the deferred eviction for the remaining segments.
        evictor.setActivePlaybackMediaId(null)
        assertTrue(playerCache.getCachedSpans("$moduleA:seg-0").isEmpty())
        assertTrue(playerCache.getCachedSpans("$moduleA:seg-1").isEmpty())
    }

    @Test
    fun continuesEvictingRemainingModuleKeysWhenSingleKeyRemovalFails() {
        val moduleA = "module:partialfail"
        val failures = mutableListOf<String>()
        val playerCache =
            object : FakeCache() {
                override fun removeResource(key: String) {
                    if (key == "$moduleA:manifest") {
                        throw IllegalStateException("locked manifest")
                    }
                    super.removeResource(key)
                }
            }.apply {
                putSpan(moduleA, 0L, 500L)
                putSpan("$moduleA:manifest", 0L, 120L)
                putSpan("$moduleA:seg-0", 0L, 400L)
            }
        val evictor =
            PlayerCacheDuplicateEvictor(
                playerCache = playerCache,
                isDownloadCompleted = { it == SONG_A },
                scheduleEviction = {},
                onEvictionFailure = { mediaId, _ -> failures += mediaId },
            )

        assertTrue(evictor.evictIfEligible(SONG_A, extraCacheKeys = setOf(moduleA)))
        assertEquals(listOf(SONG_A), failures)
        assertTrue(playerCache.getCachedSpans(moduleA).isEmpty())
        assertFalse(playerCache.getCachedSpans("$moduleA:manifest").isEmpty())
        assertTrue(playerCache.getCachedSpans("$moduleA:seg-0").isEmpty())
    }

    @Test
    fun usesCachedKeysSnapshotAndSkipsKeysScanWhenCacheSpaceIsZero() {
        val moduleA = "module:snap"
        val snapshotCache =
            object : FakeCache() {
                override fun getKeys(): java.util.NavigableSet<String> =
                    throw AssertionError("Unexpected playerCache.keys scan when snapshot is supplied")
            }.apply {
                putSpan(moduleA, 0L, 500L)
                putSpan("$moduleA:seg-0", 0L, 300L)
            }
        val snapshotEvictor =
            PlayerCacheDuplicateEvictor(
                playerCache = snapshotCache,
                isDownloadCompleted = { it == SONG_A },
                scheduleEviction = {},
            )

        assertTrue(
            snapshotEvictor.evictIfEligible(
                mediaId = SONG_A,
                extraCacheKeys = setOf(moduleA),
                cachedKeysSnapshot = listOf(moduleA, "$moduleA:seg-0", "module:other"),
            ),
        )
        assertTrue(snapshotCache.getCachedSpans(moduleA).isEmpty())
        assertTrue(snapshotCache.getCachedSpans("$moduleA:seg-0").isEmpty())

        val emptyCache =
            object : FakeCache() {
                override fun getKeys(): java.util.NavigableSet<String> =
                    throw AssertionError("Unexpected playerCache.keys scan when cacheSpace == 0")
            }
        val emptyEvictor =
            PlayerCacheDuplicateEvictor(
                playerCache = emptyCache,
                isDownloadCompleted = { it == SONG_A },
                scheduleEviction = {},
            )

        assertFalse(emptyEvictor.evictIfEligible(SONG_A, extraCacheKeys = setOf(moduleA)))
    }

    private companion object {
        const val SONG_A = "song-a"
        const val SONG_B = "song-b"
    }
}
