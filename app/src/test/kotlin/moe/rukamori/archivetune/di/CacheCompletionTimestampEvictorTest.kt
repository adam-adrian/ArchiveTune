/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.di

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import moe.rukamori.archivetune.cache.FakeCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

@OptIn(UnstableApi::class)
class CacheCompletionTimestampEvictorTest {
    private class TrackingFakeCache : FakeCache() {
        var metadataMutationCalls = 0
            private set

        override fun applyContentMetadataMutations(
            key: String,
            mutations: ContentMetadataMutations,
        ) {
            metadataMutationCalls++
            super.applyContentMetadataMutations(key, mutations)
        }

        override fun removeSpan(span: CacheSpan) {
            super.removeSpan(span)
            // Mirror SimpleCache.removeSpanInternal calling contentIndex.maybeRemove when empty.
            if (getCachedSpans(span.key).isEmpty()) {
                removeResource(span.key)
            }
        }
    }

    private fun setContentLength(
        cache: Cache,
        key: String,
        contentLength: Long,
    ) {
        val mutations = ContentMetadataMutations()
        ContentMetadataMutations.setContentLength(mutations, contentLength)
        cache.applyContentMetadataMutations(key, mutations)
    }

    @Test
    fun doesNotStampPreExistingSpansBeforeCacheInitialized() {
        val cache = TrackingFakeCache()
        setContentLength(cache, "song-1", 100L)
        var now = 1_000L
        val evictor = CacheCompletionTimestampEvictor(delegate = NoOpEvictor, clockMs = { now })

        val span = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 500L)
        evictor.onSpanAdded(cache, span)

        assertNull(readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
        assertEquals(1, cache.metadataMutationCalls) // only the initial setContentLength
    }

    @Test
    fun stampsCompletionTimestampOnlyOnceSongBecomesFullyCached() {
        val cache = TrackingFakeCache()
        setContentLength(cache, "song-1", 200L)
        var now = 2_000L
        val evictor = CacheCompletionTimestampEvictor(delegate = NoOpEvictor, clockMs = { now })
        evictor.onCacheInitialized()

        val firstHalf = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 1_500L)
        evictor.onSpanAdded(cache, firstHalf)
        assertNull(readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))

        now = 3_000L
        val secondHalf = cache.putSpan("song-1", position = 100L, length = 100L, lastTouchTimestamp = 2_500L)
        evictor.onSpanAdded(cache, secondHalf)
        assertEquals(3_000L, readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))

        // Subsequent span additions keep the original completion timestamp.
        now = 9_999L
        val mutationsBefore = cache.metadataMutationCalls
        evictor.onSpanAdded(cache, secondHalf)
        assertEquals(mutationsBefore, cache.metadataMutationCalls)
        assertEquals(3_000L, readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
    }

    @Test
    fun doesNotStampWhenContentLengthIsMissing() {
        val cache = TrackingFakeCache()
        val evictor = CacheCompletionTimestampEvictor(delegate = NoOpEvictor, clockMs = { 5_000L })
        evictor.onCacheInitialized()

        val span = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 100L)
        evictor.onSpanAdded(cache, span)

        assertNull(readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
        assertEquals(0, cache.metadataMutationCalls)
    }

    @Test
    fun doesNotStampWhenDelegateEvictsSpanImmediately() {
        val cache = TrackingFakeCache()
        setContentLength(cache, "song-1", 100L)
        val immediateEvictingDelegate =
            object : CacheEvictor by NoOpEvictor {
                override fun onSpanAdded(
                    cache: Cache,
                    span: CacheSpan,
                ) {
                    cache.removeSpan(span)
                }
            }
        val evictor = CacheCompletionTimestampEvictor(delegate = immediateEvictingDelegate, clockMs = { 5_000L })
        evictor.onCacheInitialized()

        val span = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 100L)
        evictor.onSpanAdded(cache, span)

        assertNull(readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
    }

    @Test
    fun preservesTimestampOnSpanTouched() {
        val cache = TrackingFakeCache()
        setContentLength(cache, "song-1", 100L)
        var now = 4_000L
        val evictor = CacheCompletionTimestampEvictor(delegate = NoOpEvictor, clockMs = { now })
        evictor.onCacheInitialized()

        val oldSpan = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 4_000L)
        evictor.onSpanAdded(cache, oldSpan)

        now = 99_000L
        val mutationsBeforeTouch = cache.metadataMutationCalls
        val touchedSpan = CacheSpan("song-1", 0L, 100L, 99_000L, oldSpan.file)
        evictor.onSpanTouched(cache, oldSpan, touchedSpan)

        assertEquals(mutationsBeforeTouch, cache.metadataMutationCalls)
        assertEquals(4_000L, readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
    }

    @Test
    fun clearsTimestampOnPartialEvictionAndRestampsWhenCompletedAgain() {
        val cache = TrackingFakeCache()
        setContentLength(cache, "song-1", 200L)
        var now = 1_000L
        val evictor = CacheCompletionTimestampEvictor(delegate = NoOpEvictor, clockMs = { now })
        evictor.onCacheInitialized()

        val part1 = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 900L)
        val part2 = cache.putSpan("song-1", position = 100L, length = 100L, lastTouchTimestamp = 1_000L)
        evictor.onSpanAdded(cache, part1)
        evictor.onSpanAdded(cache, part2)
        assertEquals(1_000L, readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))

        // Evict one span while another remains -> clear completion timestamp, keep contentLength.
        cache.removeSpan(part1)
        evictor.onSpanRemoved(cache, part1)
        assertNull(readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
        assertEquals(200L, ContentMetadata.getContentLength(cache.getContentMetadata("song-1")))

        // Re-cache missing span -> gets new completion timestamp.
        now = 7_500L
        val reAdded = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 7_500L)
        evictor.onSpanAdded(cache, reAdded)
        assertEquals(7_500L, readPlayerCacheCompletedAtMs(cache.getContentMetadata("song-1")))
    }

    @Test
    fun doesNotMutateMetadataWhenLastSpanIsRemoved() {
        val cache = TrackingFakeCache()
        setContentLength(cache, "song-1", 100L)
        val evictor = CacheCompletionTimestampEvictor(delegate = NoOpEvictor, clockMs = { 1_000L })
        evictor.onCacheInitialized()

        val span = cache.putSpan("song-1", position = 0L, length = 100L, lastTouchTimestamp = 1_000L)
        evictor.onSpanAdded(cache, span)

        val mutationsBeforeRemoval = cache.metadataMutationCalls
        cache.removeSpan(span)
        evictor.onSpanRemoved(cache, span)

        assertEquals(mutationsBeforeRemoval, cache.metadataMutationCalls)
    }

    @Test
    fun resolveCachedSongTimestampMsFallsBackFromMetadataToSpanTouchToDateDownload() {
        val cache = TrackingFakeCache()
        val zone = ZoneOffset.UTC
        val fallbackTime = LocalDateTime.of(2026, 12, 1, 10, 0, 0)
        val fallbackMs = fallbackTime.atZone(zone).toInstant().toEpochMilli()

        // 1. Metadata completion timestamp wins even if span touch is newer.
        cache.putSpan("with-meta", position = 0L, length = 100L, lastTouchTimestamp = 9_999L)
        cache.applyContentMetadataMutations(
            "with-meta",
            ContentMetadataMutations().set(PLAYER_CACHE_COMPLETED_AT_METADATA_KEY, 4_200L),
        )
        assertEquals(4_200L, resolveCachedSongTimestampMs(cache, "with-meta", fallbackTime, zone))

        // 2. Legacy cache entry without completion metadata falls back to max cached span touch.
        cache.putSpan("legacy-touch", position = 0L, length = 50L, lastTouchTimestamp = 1_200L)
        cache.putSpan("legacy-touch", position = 50L, length = 50L, lastTouchTimestamp = 2_800L)
        assertEquals(2_800L, resolveCachedSongTimestampMs(cache, "legacy-touch", fallbackTime, zone))

        // 3. Entry with zero touch timestamp falls back to dateDownload.
        cache.putSpan("zero-touch", position = 0L, length = 100L, lastTouchTimestamp = 0L)
        assertEquals(fallbackMs, resolveCachedSongTimestampMs(cache, "zero-touch", fallbackTime, zone))

        // 4. Entry with nothing at all returns Long.MIN_VALUE.
        assertEquals(Long.MIN_VALUE, resolveCachedSongTimestampMs(cache, "missing", null, zone))
    }

    private companion object {
        val NoOpEvictor =
            object : CacheEvictor {
                override fun requiresCacheSpanTouches(): Boolean = true

                override fun onCacheInitialized() = Unit

                override fun onStartFile(
                    cache: Cache,
                    key: String,
                    position: Long,
                    length: Long,
                ) = Unit

                override fun onSpanAdded(
                    cache: Cache,
                    span: CacheSpan,
                ) = Unit

                override fun onSpanRemoved(
                    cache: Cache,
                    span: CacheSpan,
                ) = Unit

                override fun onSpanTouched(
                    cache: Cache,
                    oldSpan: CacheSpan,
                    newSpan: CacheSpan,
                ) = Unit
            }
    }
}
