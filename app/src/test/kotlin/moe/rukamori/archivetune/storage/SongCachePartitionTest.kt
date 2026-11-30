/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.storage

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadataMutations
import moe.rukamori.archivetune.cache.FakeCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class SongCachePartitionTest {
    @Test
    fun emptyCache_returnsZerosAndEmptyKeyList() {
        val cache = FakeCache()

        val breakdown = inspectSongCache(cache)

        assertEquals(0L, breakdown.completeBytes)
        assertEquals(0L, breakdown.partialBytes)
        assertEquals(0L, breakdown.clearablePartialBytes)
        assertEquals(0L, breakdown.totalBytes)
        assertTrue(breakdown.clearablePartialKeys.isEmpty())
    }

    @Test
    fun completeSingleSpanAndContiguousMultiSpan_countTowardCompleteBytesOnly() {
        val cache = FakeCache()
        cache.putSpan("song-single", 0L, 1_000L)
        cache.setContentLength("song-single", 1_000L)

        cache.putSpan("song-multi", 0L, 400L)
        cache.putSpan("song-multi", 400L, 600L)
        cache.setContentLength("song-multi", 1_000L)

        val breakdown = inspectSongCache(cache)

        assertEquals(2_000L, breakdown.completeBytes)
        assertEquals(0L, breakdown.partialBytes)
        assertEquals(0L, breakdown.clearablePartialBytes)
        assertEquals(2_000L, breakdown.totalBytes)
        assertTrue(breakdown.clearablePartialKeys.isEmpty())
    }

    @Test
    fun incompletePrefixGappedSpansAndMissingContentLength_countAsPartialAndClearable() {
        val cache = FakeCache()
        cache.putSpan("partial-prefix", 0L, 400L)
        cache.setContentLength("partial-prefix", 1_000L)

        cache.putSpan("partial-gapped", 0L, 300L)
        cache.putSpan("partial-gapped", 500L, 500L)
        cache.setContentLength("partial-gapped", 1_000L)

        cache.putSpan("missing-length", 0L, 600L)

        val breakdown = inspectSongCache(cache)

        assertEquals(0L, breakdown.completeBytes)
        assertEquals(1_800L, breakdown.partialBytes)
        assertEquals(1_800L, breakdown.clearablePartialBytes)
        assertEquals(1_800L, breakdown.totalBytes)
        assertEquals(
            setOf("partial-prefix", "partial-gapped", "missing-length"),
            breakdown.clearablePartialKeys.toSet(),
        )
    }

    @Test
    fun protectedKeyOnPartialEntry_includedInPartialBytesButExcludedFromClearable() {
        val cache = FakeCache()
        cache.putSpan("complete-song", 0L, 1_000L)
        cache.setContentLength("complete-song", 1_000L)

        cache.putSpan("active-partial", 0L, 350L)
        cache.setContentLength("active-partial", 1_000L)

        cache.putSpan("stale-partial", 0L, 250L)
        cache.setContentLength("stale-partial", 1_000L)

        val breakdown = inspectSongCache(cache, protectedKey = "active-partial")

        assertEquals(1_000L, breakdown.completeBytes)
        assertEquals(600L, breakdown.partialBytes)
        assertEquals(250L, breakdown.clearablePartialBytes)
        assertEquals(breakdown.completeBytes + breakdown.partialBytes, breakdown.totalBytes)
        assertEquals(listOf("stale-partial"), breakdown.clearablePartialKeys)
    }

    @Test
    fun protectedKeyOnCompleteEntry_keepsPartialBytesZeroAndClearableEmpty() {
        val cache = FakeCache()
        cache.putSpan("active-complete", 0L, 1_200L)
        cache.setContentLength("active-complete", 1_200L)

        val breakdown = inspectSongCache(cache, protectedKey = "active-complete")

        assertEquals(1_200L, breakdown.completeBytes)
        assertEquals(0L, breakdown.partialBytes)
        assertEquals(0L, breakdown.clearablePartialBytes)
        assertEquals(1_200L, breakdown.totalBytes)
        assertTrue(breakdown.clearablePartialKeys.isEmpty())
    }

    @Test
    fun protectedKeysExcludesMultipleActivePartialEntriesAndReCheckRejectsProtectedOrCompleted() {
        val cache = FakeCache()
        cache.putSpan("crossfade-outgoing", 0L, 400L)
        cache.setContentLength("crossfade-outgoing", 1_000L)
        cache.putSpan("crossfade-incoming", 0L, 300L)
        cache.setContentLength("crossfade-incoming", 1_000L)
        cache.putSpan("stale-partial", 0L, 200L)
        cache.setContentLength("stale-partial", 1_000L)

        val breakdown =
            inspectSongCache(
                cache,
                protectedKeys = setOf("crossfade-outgoing", "crossfade-incoming"),
            )

        assertEquals(900L, breakdown.partialBytes)
        assertEquals(200L, breakdown.clearablePartialBytes)
        assertEquals(listOf("stale-partial"), breakdown.clearablePartialKeys)

        // Live TOCTOU re-check:
        assertTrue(isSongCacheKeyClearablePartial(cache, "stale-partial", setOf("crossfade-outgoing")))
        // Becomes protected before removal
        assertFalse(isSongCacheKeyClearablePartial(cache, "stale-partial", setOf("stale-partial")))
        // Finishes caching completely before removal
        cache.putSpan("stale-partial", 200L, 800L)
        assertFalse(isSongCacheKeyClearablePartial(cache, "stale-partial", emptySet()))
    }

    private fun FakeCache.setContentLength(
        key: String,
        length: Long,
    ) {
        applyContentMetadataMutations(
            key,
            ContentMetadataMutations().apply {
                ContentMetadataMutations.setContentLength(this, length)
            },
        )
    }

    private fun FakeCache.setExpectedSegments(
        manifestKey: String,
        suffixes: List<String>,
    ) {
        applyContentMetadataMutations(
            manifestKey,
            ContentMetadataMutations().apply {
                set(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, suffixes.joinToString(","))
            },
        )
    }

    @Test
    fun protectedModuleKeyProtectsProgressiveAndSegmentedKeysWhileKeepingInactiveModuleKeysClearable() {
        val cache = FakeCache()
        val activeModule = "module:active01"
        val staleModule = "module:stale02"

        cache.putSpan(activeModule, 0L, 400L)
        cache.setContentLength(activeModule, 1_000L)
        cache.putSpan("$activeModule:manifest", 0L, 120L)
        cache.putSpan("$activeModule:manifest:m1", 0L, 140L)
        cache.putSpan("$activeModule:seg-0", 0L, 300L)
        cache.setContentLength("$activeModule:seg-0", 1_000L)

        cache.putSpan("module:active019:seg-0", 0L, 200L)
        cache.setContentLength("module:active019:seg-0", 1_000L)
        cache.putSpan(staleModule, 0L, 250L)
        cache.setContentLength(staleModule, 1_000L)

        val breakdown = inspectSongCache(cache, protectedKeys = setOf(activeModule))

        assertEquals(0L, breakdown.completeBytes)
        assertEquals(1_410L, breakdown.partialBytes)
        assertEquals(450L, breakdown.clearablePartialBytes)
        assertEquals(setOf("module:active019:seg-0", staleModule), breakdown.clearablePartialKeys.toSet())

        assertFalse(isSongCacheKeyClearablePartial(cache, activeModule, setOf(activeModule)))
        assertFalse(isSongCacheKeyClearablePartial(cache, "$activeModule:manifest", setOf(activeModule)))
        assertFalse(isSongCacheKeyClearablePartial(cache, "$activeModule:manifest:m1", setOf(activeModule)))
        assertFalse(isSongCacheKeyClearablePartial(cache, "$activeModule:seg-0", setOf(activeModule)))
        assertTrue(isSongCacheKeyClearablePartial(cache, "module:active019:seg-0", setOf(activeModule)))
        assertTrue(isSongCacheKeyClearablePartial(cache, staleModule, setOf(activeModule)))
    }

    @Test
    fun partialHlsVodFamily_classifiesCompletedManifestAndSegmentsAsClearablePartialInAnyDeleteOrder() {
        val root = "module:hls01"
        val manifestKey = "$root:manifest"
        val seg1Key = "$root:seg1"
        val seg2Key = "$root:seg2"

        fun createPartialFamilyCache(): FakeCache =
            FakeCache().apply {
                putSpan(manifestKey, 0L, 200L)
                setContentLength(manifestKey, 200L)
                setExpectedSegments(manifestKey, listOf("seg1", "seg2", "seg3"))

                putSpan(seg1Key, 0L, 1_000L)
                setContentLength(seg1Key, 1_000L)

                putSpan(seg2Key, 0L, 1_500L)
                setContentLength(seg2Key, 1_500L)
            }

        val cacheManifestFirst = createPartialFamilyCache()
        val breakdown = inspectSongCache(cacheManifestFirst)

        assertEquals(0L, breakdown.completeBytes)
        assertEquals(2_700L, breakdown.partialBytes)
        assertEquals(2_700L, breakdown.clearablePartialBytes)
        assertEquals(setOf(manifestKey, seg1Key, seg2Key), breakdown.clearablePartialKeys.toSet())

        // Deleting manifest first must still leave completed segments clearable as part of the partial family.
        assertTrue(isSongCacheKeyClearablePartial(cacheManifestFirst, manifestKey))
        cacheManifestFirst.removeResource(manifestKey)
        assertTrue(isSongCacheKeyClearablePartial(cacheManifestFirst, seg1Key))
        cacheManifestFirst.removeResource(seg1Key)
        assertTrue(isSongCacheKeyClearablePartial(cacheManifestFirst, seg2Key))

        // Deleting segments first must still keep the manifest clearable.
        val cacheSegmentsFirst = createPartialFamilyCache()
        assertTrue(isSongCacheKeyClearablePartial(cacheSegmentsFirst, seg1Key))
        cacheSegmentsFirst.removeResource(seg1Key)
        assertTrue(isSongCacheKeyClearablePartial(cacheSegmentsFirst, seg2Key))
        cacheSegmentsFirst.removeResource(seg2Key)
        assertTrue(isSongCacheKeyClearablePartial(cacheSegmentsFirst, manifestKey))
    }

    @Test
    fun completeHlsVodFamily_countsTowardCompleteBytesAndFlipsBackToPartialOnEvictionOrIncompleteSegment() {
        val root = "module:hls02"
        val manifestKey = "$root:manifest"
        val seg1Key = "$root:seg1"
        val seg2Key = "$root:seg2"
        val cache = FakeCache()

        cache.putSpan(manifestKey, 0L, 200L)
        cache.setContentLength(manifestKey, 200L)
        cache.setExpectedSegments(manifestKey, listOf("seg1", "seg2"))

        cache.putSpan(seg1Key, 0L, 1_000L)
        cache.setContentLength(seg1Key, 1_000L)

        // While seg2 is partially cached, the entire family is partial.
        cache.putSpan(seg2Key, 0L, 500L)
        cache.setContentLength(seg2Key, 1_000L)
        assertEquals(1_700L, inspectSongCache(cache).partialBytes)
        assertTrue(isSongCacheKeyClearablePartial(cache, manifestKey))
        assertTrue(isSongCacheKeyClearablePartial(cache, seg1Key))
        assertTrue(isSongCacheKeyClearablePartial(cache, seg2Key))

        // Completing seg2 moves the whole family into completeBytes and rejects partial deletion (TOCTOU safe).
        cache.putSpan(seg2Key, 500L, 500L)
        val completeBreakdown = inspectSongCache(cache)
        assertEquals(2_200L, completeBreakdown.completeBytes)
        assertEquals(0L, completeBreakdown.partialBytes)
        assertEquals(0L, completeBreakdown.clearablePartialBytes)
        assertTrue(completeBreakdown.clearablePartialKeys.isEmpty())
        assertFalse(isSongCacheKeyClearablePartial(cache, manifestKey))
        assertFalse(isSongCacheKeyClearablePartial(cache, seg1Key))
        assertFalse(isSongCacheKeyClearablePartial(cache, seg2Key))

        // Evicting one expected segment flips the remaining complete family back to partial.
        cache.removeResource(seg2Key)
        val evictedBreakdown = inspectSongCache(cache)
        assertEquals(0L, evictedBreakdown.completeBytes)
        assertEquals(1_200L, evictedBreakdown.partialBytes)
        assertEquals(1_200L, evictedBreakdown.clearablePartialBytes)
        assertEquals(setOf(manifestKey, seg1Key), evictedBreakdown.clearablePartialKeys.toSet())
    }

    @Test
    fun segmentedFamilyWithoutExpectedMetadataOrMalformedMetadata_staysConservativelyPartial() {
        val cache = FakeCache()
        val dashRoot = "module:dash01"
        cache.putSpan("$dashRoot:manifest", 0L, 300L)
        cache.setContentLength("$dashRoot:manifest", 300L)
        cache.putSpan("$dashRoot:seg1", 0L, 900L)
        cache.setContentLength("$dashRoot:seg1", 900L)

        val badMetaRoot = "module:badmeta01"
        cache.putSpan("$badMetaRoot:manifest", 0L, 150L)
        cache.setContentLength("$badMetaRoot:manifest", 150L)
        cache.applyContentMetadataMutations(
            "$badMetaRoot:manifest",
            ContentMetadataMutations().apply {
                set(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, "seg1,bad:key")
            },
        )
        cache.putSpan("$badMetaRoot:seg1", 0L, 450L)
        cache.setContentLength("$badMetaRoot:seg1", 450L)

        // Progressive module key remains complete independently of segmented family rules.
        val progressiveKey = "module:prog01"
        cache.putSpan(progressiveKey, 0L, 2_000L)
        cache.setContentLength(progressiveKey, 2_000L)

        val breakdown = inspectSongCache(cache)

        assertEquals(2_000L, breakdown.completeBytes)
        assertEquals(1_800L, breakdown.partialBytes)
        assertEquals(1_800L, breakdown.clearablePartialBytes)
        assertEquals(
            setOf("$dashRoot:manifest", "$dashRoot:seg1", "$badMetaRoot:manifest", "$badMetaRoot:seg1"),
            breakdown.clearablePartialKeys.toSet(),
        )
        assertFalse(isSongCacheKeyClearablePartial(cache, progressiveKey))
        assertTrue(isSongCacheKeyClearablePartial(cache, "$dashRoot:seg1"))
        assertTrue(isSongCacheKeyClearablePartial(cache, "$badMetaRoot:seg1"))
    }

    @Test
    fun segmentedFamilyWithMultipleInlineManifests_usesLatestManifestAndProtectsWholeFamilyWhenProtected() {
        val root = "module:inline01"
        val oldManifest = "$root:manifest:old"
        val newManifest = "$root:manifest:new"
        val seg1Key = "$root:seg1"
        val seg2Key = "$root:seg2"
        val cache = FakeCache()

        cache.putSpan(oldManifest, 0L, 100L, lastTouchTimestamp = 100L)
        cache.setContentLength(oldManifest, 100L)
        cache.setExpectedSegments(oldManifest, listOf("seg1"))

        cache.putSpan(newManifest, 0L, 120L, lastTouchTimestamp = 200L)
        cache.setContentLength(newManifest, 120L)
        cache.setExpectedSegments(newManifest, listOf("seg1", "seg2"))

        cache.putSpan(seg1Key, 0L, 800L, lastTouchTimestamp = 150L)
        cache.setContentLength(seg1Key, 800L)

        // Newest manifest expects seg2, so the whole family (including older manifest + completed seg1) is partial.
        val unprotected = inspectSongCache(cache)
        assertEquals(0L, unprotected.completeBytes)
        assertEquals(1_020L, unprotected.partialBytes)
        assertEquals(setOf(oldManifest, newManifest, seg1Key), unprotected.clearablePartialKeys.toSet())

        // Protecting a single member or root key protects the entire segmented family.
        val protectedByMember = inspectSongCache(cache, protectedKeys = setOf(seg1Key))
        assertEquals(1_020L, protectedByMember.partialBytes)
        assertEquals(0L, protectedByMember.clearablePartialBytes)
        assertTrue(protectedByMember.clearablePartialKeys.isEmpty())
        assertFalse(isSongCacheKeyClearablePartial(cache, newManifest, setOf(seg1Key)))
        assertFalse(isSongCacheKeyClearablePartial(cache, oldManifest, setOf(seg1Key)))
        assertFalse(isSongCacheKeyClearablePartial(cache, seg1Key, setOf(root)))

        // Completing seg2 satisfies newest manifest's expected suffixes -> entire family becomes complete.
        cache.putSpan(seg2Key, 0L, 900L, lastTouchTimestamp = 250L)
        cache.setContentLength(seg2Key, 900L)
        val completed = inspectSongCache(cache)
        assertEquals(1_920L, completed.completeBytes)
        assertEquals(0L, completed.partialBytes)
        assertTrue(completed.clearablePartialKeys.isEmpty())
    }
}
