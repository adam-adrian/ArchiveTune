/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.playback

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    @Test
    fun shouldHoldPendingCrossfadeReservation_holdsOnlyUnsetOrNonPositiveDurationWhileBuffering() {
        assertTrue(shouldHoldPendingCrossfadeReservation(C.TIME_UNSET, Player.STATE_BUFFERING))
        assertTrue(shouldHoldPendingCrossfadeReservation(0L, Player.STATE_BUFFERING))
        assertTrue(shouldHoldPendingCrossfadeReservation(-1L, Player.STATE_BUFFERING))

        assertFalse(shouldHoldPendingCrossfadeReservation(C.TIME_UNSET, Player.STATE_READY))
        assertFalse(shouldHoldPendingCrossfadeReservation(0L, Player.STATE_READY))
        assertFalse(shouldHoldPendingCrossfadeReservation(180_000L, Player.STATE_BUFFERING))
        assertFalse(shouldHoldPendingCrossfadeReservation(180_000L, Player.STATE_READY))
        assertFalse(shouldHoldPendingCrossfadeReservation(C.TIME_UNSET, Player.STATE_ENDED))
        assertFalse(shouldHoldPendingCrossfadeReservation(C.TIME_UNSET, Player.STATE_IDLE))
    }

    @Test
    fun shouldAbortDeferredCrossfadeOnBuffering_triggersOnlyAfterReadyOnSameTrackWithDeferredPrepare() {
        assertTrue(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = "song-a",
                currentMediaId = "song-a",
                hasDeferredPrepare = true,
            ),
        )
        assertFalse(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_READY,
                sawReadyMediaId = "song-a",
                currentMediaId = "song-a",
                hasDeferredPrepare = true,
            ),
        )
        assertFalse(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = null,
                currentMediaId = "song-a",
                hasDeferredPrepare = true,
            ),
        )
        assertFalse(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = "",
                currentMediaId = "",
                hasDeferredPrepare = true,
            ),
        )
        assertFalse(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = "song-a",
                currentMediaId = "song-b",
                hasDeferredPrepare = true,
            ),
        )
        assertFalse(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = "song-a",
                currentMediaId = "song-a",
                hasDeferredPrepare = false,
            ),
        )
    }

    @Test
    fun crossfadeDeferringMediaPeriod_defersPrepareUntilReservationClearsAndForwardsOuterPeriod() {
        val delegate = FakeMediaPeriod()
        var reserved = true
        val listeners = mutableSetOf<() -> Unit>()
        val dispatched = mutableListOf<() -> Unit>()
        val period =
            CrossfadeDeferringMediaPeriod(
                delegate = delegate,
                mediaId = "song-b",
                shouldDeferPrepare = { reserved },
                registerDeferredPrepare = { listener ->
                    listeners += listener
                    { listeners.remove(listener) }
                },
                createPlaybackDispatcher = {
                    { action -> dispatched += action }
                },
            )

        val outerCallback = RecordingMediaPeriodCallback()
        period.prepare(outerCallback, 123_000L)

        assertEquals(0, delegate.prepareCalls)
        assertEquals(1, listeners.size)

        period.maybeThrowPrepareError()
        period.discardBuffer(50_000L, false)
        assertEquals(C.TIME_UNSET, period.readDiscontinuity())
        assertEquals(123_000L, period.bufferedPositionUs)
        assertEquals(123_000L, period.nextLoadPositionUs)
        assertFalse(period.isLoading)
        assertFalse(period.continueLoading(LoadingInfo.Builder().setPlaybackPositionUs(0L).build()))
        period.reevaluateBuffer(0L)

        assertEquals(0, delegate.maybeThrowPrepareErrorCalls)
        assertEquals(0, delegate.discardBufferCalls)
        assertEquals(0, delegate.readDiscontinuityCalls)
        assertEquals(0, delegate.bufferedPositionCalls)
        assertEquals(0, delegate.nextLoadPositionCalls)
        assertEquals(0, delegate.isLoadingCalls)
        assertEquals(0, delegate.continueLoadingCalls)
        assertEquals(0, delegate.reevaluateBufferCalls)

        reserved = false
        listeners.toList().forEach { it() }
        assertEquals(1, dispatched.size)
        assertEquals(0, delegate.prepareCalls)

        dispatched.removeAt(0).invoke()
        assertEquals(1, delegate.prepareCalls)
        assertEquals(123_000L, delegate.lastPreparePositionUs)
        assertEquals(0, listeners.size)

        delegate.triggerPrepared()
        delegate.triggerContinueLoadingRequested()
        assertSame(period, outerCallback.preparedPeriod)
        assertSame(period, outerCallback.continuedPeriod)

        delegate.loadingState = true
        delegate.bufferedPosition = 999_000L
        assertTrue(period.isLoading)
        assertEquals(999_000L, period.bufferedPositionUs)
        assertTrue(period.continueLoading(LoadingInfo.Builder().setPlaybackPositionUs(123_000L).build()))
        assertEquals(1, delegate.isLoadingCalls)
        assertEquals(1, delegate.bufferedPositionCalls)
        assertEquals(1, delegate.continueLoadingCalls)
    }

    @Test
    fun crossfadeDeferringMediaPeriod_startsImmediatelyWithoutRegisteringWhenNotDeferred() {
        val delegate = FakeMediaPeriod()
        var registerCalls = 0
        val period =
            CrossfadeDeferringMediaPeriod(
                delegate = delegate,
                mediaId = "song-b",
                shouldDeferPrepare = { false },
                registerDeferredPrepare = {
                    registerCalls++
                    {}
                },
                createPlaybackDispatcher = { { action -> action() } },
            )

        period.prepare(RecordingMediaPeriodCallback(), 0L)

        assertEquals(0, registerCalls)
        assertEquals(1, delegate.prepareCalls)
    }

    @Test
    fun crossfadeDeferringMediaPeriod_closesLostWakeupRaceAndDeduplicatesFlush() {
        val delegate = FakeMediaPeriod()
        var reserved = true
        var activeListeners = 0
        var capturedListener: (() -> Unit)? = null
        val dispatched = mutableListOf<() -> Unit>()
        val period =
            CrossfadeDeferringMediaPeriod(
                delegate = delegate,
                mediaId = "song-b",
                shouldDeferPrepare = { reserved },
                registerDeferredPrepare = { listener ->
                    activeListeners++
                    capturedListener = listener
                    reserved = false
                    {
                        activeListeners--
                    }
                },
                createPlaybackDispatcher = {
                    { action -> dispatched += action }
                },
            )

        period.prepare(RecordingMediaPeriodCallback(), 5_000L)

        assertEquals(1, delegate.prepareCalls)
        assertEquals(5_000L, delegate.lastPreparePositionUs)
        assertEquals(0, activeListeners)

        capturedListener?.invoke()
        dispatched.forEach { it() }
        assertEquals(1, delegate.prepareCalls)
    }

    @Test
    fun crossfadeDeferringMediaPeriod_markReleasedPreventsDeferredFlushAndUnregisters() {
        val delegate = FakeMediaPeriod()
        var reserved = true
        var activeListeners = 0
        var capturedListener: (() -> Unit)? = null
        val dispatched = mutableListOf<() -> Unit>()
        val period =
            CrossfadeDeferringMediaPeriod(
                delegate = delegate,
                mediaId = "song-b",
                shouldDeferPrepare = { reserved },
                registerDeferredPrepare = { listener ->
                    activeListeners++
                    capturedListener = listener
                    {
                        activeListeners--
                    }
                },
                createPlaybackDispatcher = {
                    { action -> dispatched += action }
                },
            )

        period.prepare(RecordingMediaPeriodCallback(), 0L)
        assertEquals(1, activeListeners)
        assertEquals(0, delegate.prepareCalls)

        period.markReleased()
        assertEquals(0, activeListeners)

        reserved = false
        capturedListener?.invoke()
        dispatched.forEach { it() }
        assertEquals(0, delegate.prepareCalls)
    }

    @Test
    fun resolveCrossfadeOutgoingSawReadyMediaId_preservesReadyGuardAcrossCrossfadeAndGaplessTransitions() {
        val nextSawReady = resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_READY, "song-b")
        assertEquals("song-b", nextSawReady)
        assertTrue(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = nextSawReady,
                currentMediaId = "song-b",
                hasDeferredPrepare = true,
            ),
        )

        assertNull(resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_BUFFERING, "song-b"))
        assertNull(resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_IDLE, "song-b"))
        assertNull(resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_ENDED, "song-b"))
        assertNull(resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_READY, null))
        assertNull(resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_READY, ""))
    }

    @Test
    fun inTrackSeekDiscontinuityClearsGuardThenBarrierRearmsBufferedReadySeek() {
        var sawReady = resolveCrossfadeOutgoingSawReadyMediaId(Player.STATE_READY, "song-a")
        assertEquals("song-a", sawReady)

        // Seek discontinuity clears the ready guard before transient buffering fires on seekTo()
        sawReady =
            resolveCrossfadeOutgoingSawReadyAfterDiscontinuity(
                reason = Player.DISCONTINUITY_REASON_SEEK,
                playbackState = Player.STATE_READY,
                currentSawReadyMediaId = sawReady,
                currentMediaId = "song-a",
            )
        assertNull(sawReady)
        assertFalse(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = sawReady,
                currentMediaId = "song-a",
                hasDeferredPrepare = true,
            ),
        )

        // Buffered seeks remain in STATE_READY with no new callback; FIFO barrier re-arms the guard
        sawReady =
            resolveCrossfadeOutgoingSawReadyAfterSeekBarrier(
                expectedGeneration = 1L,
                currentGeneration = 1L,
                samePlayer = true,
                playbackState = Player.STATE_READY,
                currentSawReadyMediaId = sawReady,
                currentMediaId = "song-a",
            )
        assertEquals("song-a", sawReady)
        assertTrue(
            shouldAbortDeferredCrossfadeOnBuffering(
                playbackState = Player.STATE_BUFFERING,
                sawReadyMediaId = sawReady,
                currentMediaId = "song-a",
                hasDeferredPrepare = true,
            ),
        )
    }

    @Test
    fun inTrackSeekBarrierKeepsGuardDisarmedWhileBufferingOrWhenStaleOrSwapped() {
        assertNull(
            resolveCrossfadeOutgoingSawReadyAfterSeekBarrier(
                expectedGeneration = 1L,
                currentGeneration = 1L,
                samePlayer = true,
                playbackState = Player.STATE_BUFFERING,
                currentSawReadyMediaId = null,
                currentMediaId = "song-a",
            ),
        )
        assertNull(
            resolveCrossfadeOutgoingSawReadyAfterSeekBarrier(
                expectedGeneration = 1L,
                currentGeneration = 2L,
                samePlayer = true,
                playbackState = Player.STATE_READY,
                currentSawReadyMediaId = null,
                currentMediaId = "song-a",
            ),
        )
        assertEquals(
            "song-b",
            resolveCrossfadeOutgoingSawReadyAfterSeekBarrier(
                expectedGeneration = 1L,
                currentGeneration = 2L,
                samePlayer = true,
                playbackState = Player.STATE_READY,
                currentSawReadyMediaId = "song-b",
                currentMediaId = "song-b",
            ),
        )
        assertEquals(
            "song-b",
            resolveCrossfadeOutgoingSawReadyAfterSeekBarrier(
                expectedGeneration = 1L,
                currentGeneration = 1L,
                samePlayer = false,
                playbackState = Player.STATE_READY,
                currentSawReadyMediaId = "song-b",
                currentMediaId = "song-b",
            ),
        )
    }

    @Test
    fun seekAdjustmentDiscontinuityPreservesReadyGuardInReadyAndClearsInBuffering() {
        assertEquals(
            "song-a",
            resolveCrossfadeOutgoingSawReadyAfterDiscontinuity(
                reason = Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT,
                playbackState = Player.STATE_READY,
                currentSawReadyMediaId = null,
                currentMediaId = "song-a",
            ),
        )
        assertNull(
            resolveCrossfadeOutgoingSawReadyAfterDiscontinuity(
                reason = Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT,
                playbackState = Player.STATE_BUFFERING,
                currentSawReadyMediaId = "song-a",
                currentMediaId = "song-a",
            ),
        )
        assertEquals(
            "song-a",
            resolveCrossfadeOutgoingSawReadyAfterDiscontinuity(
                reason = Player.DISCONTINUITY_REASON_INTERNAL,
                playbackState = Player.STATE_BUFFERING,
                currentSawReadyMediaId = "song-a",
                currentMediaId = "song-a",
            ),
        )
    }

    private class RecordingMediaPeriodCallback : MediaPeriod.Callback {
        var preparedPeriod: MediaPeriod? = null
        var continuedPeriod: MediaPeriod? = null

        override fun onPrepared(mediaPeriod: MediaPeriod) {
            preparedPeriod = mediaPeriod
        }

        override fun onContinueLoadingRequested(source: MediaPeriod) {
            continuedPeriod = source
        }
    }

    private class FakeMediaPeriod : MediaPeriod {
        var prepareCalls = 0
        var lastPreparePositionUs = 0L
        var lastCallback: MediaPeriod.Callback? = null
        var maybeThrowPrepareErrorCalls = 0
        var discardBufferCalls = 0
        var readDiscontinuityCalls = 0
        var bufferedPositionCalls = 0
        var nextLoadPositionCalls = 0
        var continueLoadingCalls = 0
        var isLoadingCalls = 0
        var reevaluateBufferCalls = 0
        var loadingState = false
        var bufferedPosition = 0L

        fun triggerPrepared() {
            lastCallback?.onPrepared(this)
        }

        fun triggerContinueLoadingRequested() {
            lastCallback?.onContinueLoadingRequested(this)
        }

        override fun prepare(
            callback: MediaPeriod.Callback,
            positionUs: Long,
        ) {
            prepareCalls++
            lastCallback = callback
            lastPreparePositionUs = positionUs
        }

        override fun maybeThrowPrepareError() {
            maybeThrowPrepareErrorCalls++
        }

        override fun getTrackGroups(): TrackGroupArray = TrackGroupArray.EMPTY

        override fun selectTracks(
            selections: Array<ExoTrackSelection?>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long,
        ): Long = positionUs

        override fun discardBuffer(
            positionUs: Long,
            toKeyframe: Boolean,
        ) {
            discardBufferCalls++
        }

        override fun readDiscontinuity(): Long {
            readDiscontinuityCalls++
            return C.TIME_UNSET
        }

        override fun seekToUs(positionUs: Long): Long = positionUs

        override fun getAdjustedSeekPositionUs(
            positionUs: Long,
            seekParameters: SeekParameters,
        ): Long = positionUs

        override fun getBufferedPositionUs(): Long {
            bufferedPositionCalls++
            return bufferedPosition
        }

        override fun getNextLoadPositionUs(): Long {
            nextLoadPositionCalls++
            return bufferedPosition
        }

        override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
            continueLoadingCalls++
            return true
        }

        override fun isLoading(): Boolean {
            isLoadingCalls++
            return loadingState
        }

        override fun reevaluateBuffer(positionUs: Long) {
            reevaluateBufferCalls++
        }
    }
}
