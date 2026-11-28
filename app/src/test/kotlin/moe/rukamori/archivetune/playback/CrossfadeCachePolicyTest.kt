/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossfadeCachePolicyTest {
    @Test
    fun shouldSuppressCrossfadeOutgoingWrite_suppressesOnlyOutgoingRequestsForReservedIncomingMedia() {
        assertTrue(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                requestedMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = false,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                requestedMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                requestedMediaId = "song-a",
            ),
        )
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                requestedMediaId = "song-c",
            ),
        )
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                requestedMediaId = null,
            ),
        )
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                requestedMediaId = "",
            ),
        )
    }

    @Test
    fun shouldSuppressCrossfadeOutgoingWrite_ignoresRepeatOneAndDuplicateAdjacentMedia() {
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 2,
                outgoingMediaId = "song-a",
                incomingIndex = 2,
                incomingMediaId = "song-a",
                requestedMediaId = "song-a",
            ),
        )
        assertFalse(
            shouldSuppressCrossfadeOutgoingWrite(
                isOutgoingPlayer = true,
                outgoingIndex = 2,
                outgoingMediaId = "song-a",
                incomingIndex = 3,
                incomingMediaId = "song-a",
                requestedMediaId = "song-a",
            ),
        )
    }

    @Test
    fun shouldDeferCrossfadeOutgoingLoad_defersOnlyOutgoingPlayerLoadingReservedIncomingWindow() {
        assertTrue(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 1,
                loadingMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = false,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 1,
                loadingMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 0,
                loadingMediaId = "song-a",
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 2,
                loadingMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 1,
                loadingMediaId = "song-c",
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 1,
                loadingMediaId = null,
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 0,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-b",
                loadingWindowIndex = 1,
                loadingMediaId = "",
            ),
        )
    }

    @Test
    fun shouldDeferCrossfadeOutgoingLoad_ignoresRepeatOneAndDuplicateAdjacentMedia() {
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 1,
                outgoingMediaId = "song-a",
                incomingIndex = 1,
                incomingMediaId = "song-a",
                loadingWindowIndex = 1,
                loadingMediaId = "song-a",
            ),
        )
        assertFalse(
            shouldDeferCrossfadeOutgoingLoad(
                isOutgoingPlayer = true,
                outgoingIndex = 1,
                outgoingMediaId = "song-a",
                incomingIndex = 2,
                incomingMediaId = "song-a",
                loadingWindowIndex = 2,
                loadingMediaId = "song-a",
            ),
        )
    }

    @Test
    fun playerCacheWritePolicy_suppressedForCrossfadeDisablesWritesAndMetadataPersistence() {
        assertFalse(
            shouldWriteToPlayerCache(
                lowDataModeActive = false,
                maxSongCacheSizeMb = -1,
                suppressedForCrossfade = true,
            ),
        )
        assertFalse(
            shouldWriteToPlayerCache(
                lowDataModeActive = false,
                maxSongCacheSizeMb = 512,
                suppressedForCrossfade = true,
            ),
        )
        assertTrue(
            shouldWriteToPlayerCache(
                lowDataModeActive = false,
                maxSongCacheSizeMb = 512,
                suppressedForCrossfade = false,
            ),
        )

        assertFalse(
            shouldPersistPlayerCacheMetadata(
                cacheBypassed = false,
                lowDataModeActive = false,
                maxSongCacheSizeMb = -1,
                hasExistingCachedSpans = false,
                suppressedForCrossfade = true,
            ),
        )
        assertFalse(
            shouldPersistPlayerCacheMetadata(
                cacheBypassed = false,
                lowDataModeActive = false,
                maxSongCacheSizeMb = 512,
                hasExistingCachedSpans = true,
                suppressedForCrossfade = true,
            ),
        )
        assertTrue(
            shouldPersistPlayerCacheMetadata(
                cacheBypassed = false,
                lowDataModeActive = false,
                maxSongCacheSizeMb = 512,
                hasExistingCachedSpans = true,
                suppressedForCrossfade = false,
            ),
        )
    }

    @Test
    fun shouldBlockFadingOutgoing_blocksNonOutgoingMediaOnlyOnFadingOutgoingPlayer() {
        assertTrue(
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = true,
                fadingOutgoingMediaId = "song-a",
                targetMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = true,
                fadingOutgoingMediaId = "song-a",
                targetMediaId = "song-a",
            ),
        )
        assertFalse(
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = false,
                fadingOutgoingMediaId = "song-a",
                targetMediaId = "song-b",
            ),
        )
        assertFalse(
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = true,
                fadingOutgoingMediaId = "song-a",
                targetMediaId = null,
            ),
        )
        assertFalse(
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = true,
                fadingOutgoingMediaId = "song-a",
                targetMediaId = "",
            ),
        )
    }
}
