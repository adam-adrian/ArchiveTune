/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.playback

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArraySet

internal data class CrossfadePlan(
    val outgoingMediaId: String,
    val outgoingIndex: Int,
    val incomingMediaId: String,
    val incomingIndex: Int,
    val triggerPositionMs: Long,
    val fadeDurationMs: Long,
) {
    val prepareAtPositionMs: Long
        get() = (triggerPositionMs - CrossfadeHandler.PREPARE_LEAD_MS).coerceAtLeast(0L)

    companion object {
        fun triggerPositionMs(
            durationMs: Long,
            fadeDurationMs: Long,
        ): Long? {
            if (durationMs == C.TIME_UNSET || fadeDurationMs <= 0L || durationMs <= fadeDurationMs) return null
            return durationMs - fadeDurationMs
        }
    }
}

internal data class CrossfadeOutgoingReservation(
    val outgoingPlayer: ExoPlayer,
    val outgoingIndex: Int,
    val outgoingMediaId: String,
    val incomingIndex: Int,
    val incomingMediaId: String,
)

internal fun shouldSuppressCrossfadeOutgoingWrite(
    isOutgoingPlayer: Boolean,
    outgoingIndex: Int,
    outgoingMediaId: String,
    incomingIndex: Int,
    incomingMediaId: String,
    requestedMediaId: String?,
): Boolean =
    isOutgoingPlayer &&
        incomingIndex != outgoingIndex &&
        incomingMediaId != outgoingMediaId &&
        !requestedMediaId.isNullOrEmpty() &&
        requestedMediaId == incomingMediaId

internal fun shouldDeferCrossfadeOutgoingLoad(
    isOutgoingPlayer: Boolean,
    outgoingIndex: Int,
    outgoingMediaId: String,
    incomingIndex: Int,
    incomingMediaId: String,
    loadingWindowIndex: Int,
    loadingMediaId: String?,
): Boolean =
    isOutgoingPlayer &&
        incomingIndex != outgoingIndex &&
        incomingMediaId != outgoingMediaId &&
        loadingWindowIndex == incomingIndex &&
        !loadingMediaId.isNullOrEmpty() &&
        loadingMediaId == incomingMediaId

internal fun shouldBlockFadingOutgoing(
    isFadingOutgoingPlayer: Boolean,
    fadingOutgoingMediaId: String,
    targetMediaId: String?,
): Boolean =
    isFadingOutgoingPlayer &&
        !targetMediaId.isNullOrEmpty() &&
        targetMediaId != fadingOutgoingMediaId

internal fun shouldHoldPendingCrossfadeReservation(
    durationMs: Long,
    @Player.State playbackState: Int,
): Boolean =
    (durationMs == C.TIME_UNSET || durationMs <= 0L) &&
        playbackState == Player.STATE_BUFFERING

internal fun resolveCrossfadeOutgoingSawReadyMediaId(
    @Player.State playbackState: Int,
    currentMediaId: String?,
): String? = currentMediaId?.takeIf { playbackState == Player.STATE_READY && it.isNotEmpty() }

internal fun shouldAbortDeferredCrossfadeOnBuffering(
    @Player.State playbackState: Int,
    sawReadyMediaId: String?,
    currentMediaId: String?,
    hasDeferredPrepare: Boolean,
): Boolean =
    playbackState == Player.STATE_BUFFERING &&
        !sawReadyMediaId.isNullOrEmpty() &&
        sawReadyMediaId == currentMediaId &&
        hasDeferredPrepare

private fun defaultPlaybackDispatcher(): ((() -> Unit) -> Unit) {
    val looper = Looper.myLooper() ?: return { action -> action() }
    val handler = Handler(looper)
    return { action ->
        if (Looper.myLooper() === looper) {
            action()
        } else {
            handler.post(action)
        }
    }
}

@OptIn(UnstableApi::class)
internal class CrossfadeDeferringMediaSourceFactory(
    private val delegate: MediaSource.Factory,
    private val shouldDeferPrepare: (mediaId: String?) -> Boolean,
    private val registerDeferredPrepare: (() -> Unit) -> () -> Unit,
    private val createPlaybackDispatcher: () -> ((() -> Unit) -> Unit) = ::defaultPlaybackDispatcher,
) : MediaSource.Factory by delegate {
    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider,
    ): MediaSource.Factory {
        delegate.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    ): MediaSource.Factory {
        delegate.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        CrossfadeDeferringMediaSource(
            delegate = delegate.createMediaSource(mediaItem),
            shouldDeferPrepare = shouldDeferPrepare,
            registerDeferredPrepare = registerDeferredPrepare,
            createPlaybackDispatcher = createPlaybackDispatcher,
        )
}

@OptIn(UnstableApi::class)
internal class CrossfadeDeferringMediaSource(
    delegate: MediaSource,
    private val shouldDeferPrepare: (mediaId: String?) -> Boolean,
    private val registerDeferredPrepare: (() -> Unit) -> () -> Unit,
    private val createPlaybackDispatcher: () -> ((() -> Unit) -> Unit) = ::defaultPlaybackDispatcher,
) : WrappingMediaSource(delegate) {
    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long,
    ): MediaPeriod =
        CrossfadeDeferringMediaPeriod(
            delegate = super.createPeriod(id, allocator, startPositionUs),
            mediaId = mediaItem.mediaId,
            shouldDeferPrepare = shouldDeferPrepare,
            registerDeferredPrepare = registerDeferredPrepare,
            createPlaybackDispatcher = createPlaybackDispatcher,
        )

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        if (mediaPeriod is CrossfadeDeferringMediaPeriod) {
            mediaPeriod.markReleased()
            super.releasePeriod(mediaPeriod.delegate)
        } else {
            super.releasePeriod(mediaPeriod)
        }
    }
}

@OptIn(UnstableApi::class)
internal class CrossfadeDeferringMediaPeriod(
    internal val delegate: MediaPeriod,
    private val mediaId: String?,
    private val shouldDeferPrepare: (mediaId: String?) -> Boolean,
    private val registerDeferredPrepare: (() -> Unit) -> () -> Unit,
    private val createPlaybackDispatcher: () -> ((() -> Unit) -> Unit) = ::defaultPlaybackDispatcher,
) : MediaPeriod by delegate, MediaPeriod.Callback {
    private var outerCallback: MediaPeriod.Callback? = null
    private var pendingPositionUs: Long = 0L
    private var delegatePrepareStarted = false
    private var released = false
    private var unregisterListener: (() -> Unit)? = null

    override fun prepare(
        callback: MediaPeriod.Callback,
        positionUs: Long,
    ) {
        if (released) return
        outerCallback = callback
        pendingPositionUs = positionUs
        if (!shouldDeferPrepare(mediaId)) {
            startDelegatePrepare(positionUs)
            return
        }
        val dispatch = createPlaybackDispatcher()
        unregisterListener?.invoke()
        unregisterListener = registerDeferredPrepare { dispatch(::tryFlushDeferredPrepare) }
        if (!shouldDeferPrepare(mediaId)) {
            tryFlushDeferredPrepare()
        }
    }

    private fun tryFlushDeferredPrepare() {
        if (released || delegatePrepareStarted) return
        if (outerCallback == null) return
        if (shouldDeferPrepare(mediaId)) return
        startDelegatePrepare(pendingPositionUs)
    }

    private fun startDelegatePrepare(positionUs: Long) {
        if (released || delegatePrepareStarted) return
        delegatePrepareStarted = true
        unregisterListener?.invoke()
        unregisterListener = null
        delegate.prepare(this, positionUs)
    }

    override fun maybeThrowPrepareError() {
        if (delegatePrepareStarted) {
            delegate.maybeThrowPrepareError()
        }
    }

    override fun discardBuffer(
        positionUs: Long,
        toKeyframe: Boolean,
    ) {
        if (delegatePrepareStarted) {
            delegate.discardBuffer(positionUs, toKeyframe)
        }
    }

    override fun readDiscontinuity(): Long =
        if (delegatePrepareStarted) delegate.readDiscontinuity() else C.TIME_UNSET

    override fun getBufferedPositionUs(): Long =
        if (delegatePrepareStarted) delegate.bufferedPositionUs else pendingPositionUs

    override fun getNextLoadPositionUs(): Long =
        if (delegatePrepareStarted) delegate.nextLoadPositionUs else pendingPositionUs

    override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
        if (!delegatePrepareStarted) {
            if (!shouldDeferPrepare(mediaId)) {
                tryFlushDeferredPrepare()
            }
            return false
        }
        return delegate.continueLoading(loadingInfo)
    }

    override fun isLoading(): Boolean =
        delegatePrepareStarted && delegate.isLoading

    override fun reevaluateBuffer(positionUs: Long) {
        if (delegatePrepareStarted) {
            delegate.reevaluateBuffer(positionUs)
        }
    }

    override fun onPrepared(mediaPeriod: MediaPeriod) {
        if (!released) {
            outerCallback?.onPrepared(this)
        }
    }

    override fun onContinueLoadingRequested(source: MediaPeriod) {
        if (!released) {
            outerCallback?.onContinueLoadingRequested(this)
        }
    }

    internal fun markReleased() {
        released = true
        outerCallback = null
        unregisterListener?.invoke()
        unregisterListener = null
    }
}

@OptIn(UnstableApi::class)
internal class CrossfadeAwareLoadControl(
    private val delegate: LoadControl,
    private val shouldDeferLoading: (windowIndex: Int, mediaId: String?) -> Boolean,
) : LoadControl by delegate {
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    override fun onPrepared(playerId: PlayerId) {
        delegate.onPrepared(playerId)
    }

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection?>,
    ) {
        delegate.onTracksSelected(parameters, trackGroups, trackSelections)
    }

    override fun onStopped(playerId: PlayerId) {
        delegate.onStopped(playerId)
    }

    override fun onReleased(playerId: PlayerId) {
        delegate.onReleased(playerId)
    }

    override fun getBackBufferDurationUs(playerId: PlayerId): Long =
        delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (shouldDefer(parameters.timeline, parameters.mediaPeriodId)) return false
        return delegate.shouldContinueLoading(parameters)
    }

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean {
        if (shouldDefer(timeline, mediaPeriodId)) return false
        return delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldStartPlayback(parameters)

    private fun shouldDefer(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ): Boolean {
        if (timeline.isEmpty) return false
        val periodIndex = timeline.getIndexOfPeriod(mediaPeriodId.periodUid)
        if (periodIndex == C.INDEX_UNSET) return false
        val windowIndex = timeline.getPeriod(periodIndex, period).windowIndex
        if (windowIndex !in 0 until timeline.windowCount) return false
        val mediaId = timeline.getWindow(windowIndex, window).mediaItem.mediaId
        return shouldDeferLoading(windowIndex, mediaId)
    }
}

@OptIn(UnstableApi::class)
internal class CrossfadeHandler(
    private val scope: () -> CoroutineScope,
    private val host: SwappableLocalPlayer,
    private val isLocalPlayback: () -> Boolean,
    private val canStart: () -> Boolean,
    private val createPlayer: () -> ExoPlayer,
    private val activatePlayer: (target: ExoPlayer, source: ExoPlayer) -> Unit,
    private val releasePlayer: (ExoPlayer) -> Unit,
    private val volumeFor: (mediaId: String) -> Float,
    private val onFadeFinished: () -> Unit,
    private val onAbandoned: (CrossfadePlan) -> Unit,
    private val onProtectedMediaChanged: () -> Unit = {},
) {
    private class ActiveFade(
        val outgoing: ExoPlayer,
        val active: ExoPlayer,
        val outgoingMediaId: String,
        val incomingMediaId: String,
        val outgoingStartMs: Long,
        val outgoingEndMs: Long,
        val fadeDurationMs: Long,
    ) {
        var job: Job? = null
    }

    private var scheduledPlan: CrossfadePlan? = null
    private var prepareMessage: PlayerMessage? = null
    private var startMessage: PlayerMessage? = null
    private var incoming: ExoPlayer? = null
    @Volatile
    private var incomingPlan: CrossfadePlan? = null
    @Volatile
    private var fade: ActiveFade? = null

    private class DeferredPrepareEntry(
        val player: ExoPlayer?,
        val onChanged: () -> Unit,
    )

    private val deferredPrepareEntries = CopyOnWriteArraySet<DeferredPrepareEntry>()

    @Volatile
    private var outgoingReservation: CrossfadeOutgoingReservation? = null

    val isFading: Boolean
        get() = fade != null

    val activeMediaIds: Set<String>
        get() =
            buildSet {
                incomingPlan?.let {
                    add(it.outgoingMediaId)
                    add(it.incomingMediaId)
                }
                fade?.let {
                    add(it.outgoingMediaId)
                    add(it.incomingMediaId)
                }
            }

    fun shouldDeferOutgoingPrepare(
        player: ExoPlayer,
        mediaId: String?,
    ): Boolean = shouldSuppressOutgoingCacheWrite(player, mediaId)

    fun registerDeferredPrepareListener(
        player: ExoPlayer?,
        listener: () -> Unit,
    ): () -> Unit {
        val entry = DeferredPrepareEntry(player = player, onChanged = listener)
        deferredPrepareEntries.add(entry)
        return { deferredPrepareEntries.remove(entry) }
    }

    fun hasDeferredPrepare(player: ExoPlayer): Boolean =
        deferredPrepareEntries.any { it.player === player }

    private fun notifyDeferredPrepareListeners() {
        for (entry in deferredPrepareEntries) {
            entry.onChanged()
        }
    }

    private fun updateOutgoingReservation(nextReservation: CrossfadeOutgoingReservation?) {
        val previous = outgoingReservation
        outgoingReservation = nextReservation
        if (previous != nextReservation) {
            notifyDeferredPrepareListeners()
        }
    }

    fun shouldSuppressOutgoingCacheWrite(
        player: ExoPlayer,
        mediaId: String?,
    ): Boolean {
        val activeFade = fade
        if (
            activeFade != null &&
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = activeFade.outgoing === player,
                fadingOutgoingMediaId = activeFade.outgoingMediaId,
                targetMediaId = mediaId,
            )
        ) {
            return true
        }
        val reservation = outgoingReservation ?: return false
        return shouldSuppressCrossfadeOutgoingWrite(
            isOutgoingPlayer = reservation.outgoingPlayer === player,
            outgoingIndex = reservation.outgoingIndex,
            outgoingMediaId = reservation.outgoingMediaId,
            incomingIndex = reservation.incomingIndex,
            incomingMediaId = reservation.incomingMediaId,
            requestedMediaId = mediaId,
        )
    }

    fun shouldDeferOutgoingLoad(
        player: ExoPlayer,
        loadingWindowIndex: Int,
        loadingMediaId: String?,
    ): Boolean {
        val activeFade = fade
        if (
            activeFade != null &&
            shouldBlockFadingOutgoing(
                isFadingOutgoingPlayer = activeFade.outgoing === player,
                fadingOutgoingMediaId = activeFade.outgoingMediaId,
                targetMediaId = loadingMediaId,
            )
        ) {
            return true
        }
        val reservation = outgoingReservation ?: return false
        return shouldDeferCrossfadeOutgoingLoad(
            isOutgoingPlayer = reservation.outgoingPlayer === player,
            outgoingIndex = reservation.outgoingIndex,
            outgoingMediaId = reservation.outgoingMediaId,
            incomingIndex = reservation.incomingIndex,
            incomingMediaId = reservation.incomingMediaId,
            loadingWindowIndex = loadingWindowIndex,
            loadingMediaId = loadingMediaId,
        )
    }

    private val incomingListener =
        object : Player.Listener {
            override fun onEvents(
                player: Player,
                events: Player.Events,
            ) {
                if (!events.contains(Player.EVENT_PLAYER_ERROR)) return
                val error = player.playerError ?: return
                Timber.tag(TAG).w(error, "Crossfade incoming player failed")
                scope().launch {
                    if (incoming !== player) return@launch
                    val plan = incomingPlan
                    clearSchedule()
                    plan?.let(onAbandoned)
                }
            }
        }

    private val outgoingListener =
        object : Player.Listener {
            override fun onEvents(
                player: Player,
                events: Player.Events,
            ) {
                val ended = player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE
                if (!events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAYER_ERROR)) return
                if (!ended && player.playerError == null) return
                scope().launch {
                    if (fade?.outgoing === player) finishFade()
                }
            }
        }

    private val activeListener =
        object : Player.Listener {
            override fun onEvents(
                player: Player,
                events: Player.Events,
            ) {
                if (!events.containsAny(
                        Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                    )
                ) {
                    return
                }
                fade?.takeIf { it.active === player }?.let(::syncOutgoingTransport)
            }
        }

    fun schedule(
        plan: CrossfadePlan?,
        pendingReservation: CrossfadeOutgoingReservation? = null,
    ) {
        if (plan != null && plan == scheduledPlan && startMessage?.isCanceled == false) {
            val player = host.exoPlayer
            val position = player.currentPosition
            if (position < plan.triggerPositionMs) {
                updateOutgoingReservation(plan.toOutgoingReservation(player))
                if (position >= plan.prepareAtPositionMs && incoming == null) prepareIncoming(plan)
                return
            }
        }
        if (plan == null) {
            val validPending =
                if (host.canSwap) {
                    val currentPlayer = host.exoPlayer
                    pendingReservation?.takeIf {
                        it.outgoingPlayer === currentPlayer &&
                            it.incomingIndex != it.outgoingIndex &&
                            it.incomingMediaId != it.outgoingMediaId
                    }
                } else {
                    null
                }
            clearSchedule(nextReservation = validPending)
            return
        }
        if (!host.canSwap) {
            clearSchedule()
            return
        }
        val player = host.exoPlayer
        if (!matchesSource(plan, player)) {
            clearSchedule()
            return
        }
        val position = player.currentPosition
        if (position >= plan.triggerPositionMs) {
            clearSchedule()
            return
        }
        clearSchedule(nextReservation = plan.toOutgoingReservation(player))
        scheduledPlan = plan
        if (position >= plan.prepareAtPositionMs) {
            prepareIncoming(plan)
        } else {
            prepareMessage =
                player.sendMessageAt(plan.outgoingIndex, plan.prepareAtPositionMs) {
                    if (scheduledPlan == plan) prepareIncoming(plan)
                }
        }
        startMessage =
            player.sendMessageAt(plan.outgoingIndex, plan.triggerPositionMs) {
                if (scheduledPlan == plan) start(plan)
            }
    }

    fun clearSchedule() {
        clearSchedule(nextReservation = null)
    }

    private fun clearSchedule(nextReservation: CrossfadeOutgoingReservation?) {
        prepareMessage?.cancel()
        prepareMessage = null
        startMessage?.cancel()
        startMessage = null
        scheduledPlan = null
        updateOutgoingReservation(nextReservation)
        releaseIncoming()
    }

    fun finishFade() {
        finishFade(notify = true)
    }

    fun cancel() {
        clearSchedule()
        finishFade(notify = false)
    }

    private fun prepareIncoming(plan: CrossfadePlan) {
        prepareMessage?.cancel()
        prepareMessage = null
        val source = host.exoPlayer
        if (!matchesSource(plan, source)) return
        releaseIncoming()
        val next =
            runCatching(createPlayer)
                .onFailure { Timber.tag(TAG).e(it, "Unable to create crossfade player") }
                .getOrNull() ?: return
        next.addListener(incomingListener)
        next.volume = 0f
        next.playWhenReady = false
        loadQueue(next, source, plan)
        incoming = next
        incomingPlan = plan
        onProtectedMediaChanged()
        next.prepare()
    }

    private fun start(plan: CrossfadePlan) {
        startMessage = null
        prepareMessage?.cancel()
        prepareMessage = null
        scheduledPlan = null
        val source = host.exoPlayer
        if (!source.playWhenReady || !isLocalPlayback() || !canStart() || !matchesSource(plan, source)) {
            clearOutgoingReservationIfOwnedBy(source)
            releaseIncoming()
            return
        }
        finishFade(notify = false)

        val prepared = incoming?.takeIf { incomingPlan == plan && it.playerError == null }
        if (prepared == null) releaseIncoming()
        incoming = null
        incomingPlan = null
        val next =
            prepared?.also {
                if (queueMatches(it, source, plan)) {
                    syncQueueModes(it, source)
                } else {
                    loadQueue(it, source, plan)
                }
            } ?: runCatching(createPlayer)
                .onFailure { Timber.tag(TAG).e(it, "Unable to create crossfade player") }
                .getOrNull()
                ?.also {
                    loadQueue(it, source, plan)
                    it.prepare()
                }
        if (next == null) {
            clearOutgoingReservationIfOwnedBy(source)
            onProtectedMediaChanged()
            onAbandoned(plan)
            return
        }
        next.removeListener(incomingListener)
        activatePlayer(next, source)

        val outgoingEndMs = source.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: (plan.triggerPositionMs + plan.fadeDurationMs)
        val state =
            ActiveFade(
                outgoing = source,
                active = next,
                outgoingMediaId = plan.outgoingMediaId,
                incomingMediaId = plan.incomingMediaId,
                outgoingStartMs = source.currentPosition.coerceAtMost(outgoingEndMs),
                outgoingEndMs = outgoingEndMs,
                fadeDurationMs = plan.fadeDurationMs,
            )
        fade = state
        onProtectedMediaChanged()
        next.volume = 0f
        next.playWhenReady = true
        if (!host.swapTo(next)) {
            fade = null
            clearOutgoingReservationIfOwnedBy(source)
            releasePlayer(next)
            onProtectedMediaChanged()
            notifyDeferredPrepareListeners()
            onAbandoned(plan)
            return
        }
        if (fade !== state) {
            clearOutgoingReservationIfOwnedBy(source)
            onProtectedMediaChanged()
            notifyDeferredPrepareListeners()
            return
        }

        retireOutgoing(source)
        clearOutgoingReservationIfOwnedBy(source)
        source.addListener(outgoingListener)
        next.addListener(activeListener)
        syncOutgoingTransport(state)
        state.job = scope().launch { runFade(state) }
    }

    private suspend fun runFade(state: ActiveFade) {
        while (currentCoroutineContext().isActive && fade === state) {
            if (!isLocalPlayback()) break
            val outgoing = state.outgoing
            if (outgoing.playbackState == Player.STATE_ENDED || outgoing.playbackState == Player.STATE_IDLE) break
            val active = host.exoPlayer
            if (active !== state.active || active.currentMediaItem?.mediaId != state.incomingMediaId) break

            val outgoingProgress = progress(outgoing.currentPosition - state.outgoingStartMs, state.outgoingEndMs - state.outgoingStartMs)
            val incomingProgress = maxOf(outgoingProgress, progress(active.currentPosition, state.fadeDurationMs))
            val fadeOut = (1f - outgoingProgress) * (1f - outgoingProgress)
            val fadeIn = 1f - (1f - incomingProgress) * (1f - incomingProgress)
            outgoing.volume = volumeFor(state.outgoingMediaId) * fadeOut
            active.volume = volumeFor(state.incomingMediaId) * fadeIn
            if (outgoingProgress >= 1f) break

            delay(if (active.playWhenReady) FRAME_MS else IDLE_FRAME_MS)
        }
        if (fade === state) finishFade(notify = true)
    }

    private fun finishFade(notify: Boolean) {
        val state = fade ?: return
        fade = null
        state.job?.cancel()
        state.job = null
        state.active.removeListener(activeListener)
        state.outgoing.removeListener(outgoingListener)
        clearOutgoingReservationIfOwnedBy(state.outgoing)
        releasePlayer(state.outgoing)
        onProtectedMediaChanged()
        notifyDeferredPrepareListeners()
        if (notify) onFadeFinished()
    }

    private fun CrossfadePlan.toOutgoingReservation(outgoingPlayer: ExoPlayer): CrossfadeOutgoingReservation? =
        if (incomingIndex == outgoingIndex || incomingMediaId == outgoingMediaId) {
            null
        } else {
            CrossfadeOutgoingReservation(
                outgoingPlayer = outgoingPlayer,
                outgoingIndex = outgoingIndex,
                outgoingMediaId = outgoingMediaId,
                incomingIndex = incomingIndex,
                incomingMediaId = incomingMediaId,
            )
        }

    private fun clearOutgoingReservationIfOwnedBy(player: ExoPlayer) {
        if (outgoingReservation?.outgoingPlayer === player) {
            updateOutgoingReservation(null)
        }
    }

    private fun syncOutgoingTransport(state: ActiveFade) {
        val active = state.active
        state.outgoing.playbackParameters = active.playbackParameters
        state.outgoing.playWhenReady =
            active.playWhenReady && active.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
    }

    private fun retireOutgoing(player: ExoPlayer) {
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.shuffleModeEnabled = false
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex + 1 < player.mediaItemCount) player.removeMediaItems(currentIndex + 1, player.mediaItemCount)
        if (currentIndex > 0) player.removeMediaItems(0, currentIndex)
    }

    private fun releaseIncoming() {
        val hadIncoming = incoming != null || incomingPlan != null
        val player = incoming
        incoming = null
        incomingPlan = null
        if (player != null) {
            player.removeListener(incomingListener)
            releasePlayer(player)
        }
        if (hadIncoming) {
            onProtectedMediaChanged()
        }
    }

    private fun loadQueue(
        target: ExoPlayer,
        source: ExoPlayer,
        plan: CrossfadePlan,
    ) {
        target.setMediaItems(source.mediaItems(), plan.incomingIndex, 0L)
        syncQueueModes(target, source)
    }

    private fun syncQueueModes(
        target: ExoPlayer,
        source: ExoPlayer,
    ) {
        if (source.shuffleOrder.length == target.mediaItemCount) target.setShuffleOrder(source.shuffleOrder)
        target.repeatMode = source.repeatMode
        target.shuffleModeEnabled = source.shuffleModeEnabled
        target.playbackParameters = source.playbackParameters
    }

    private fun matchesSource(
        plan: CrossfadePlan,
        source: ExoPlayer,
    ): Boolean =
        source.currentMediaItemIndex == plan.outgoingIndex &&
            source.currentMediaItem?.mediaId == plan.outgoingMediaId &&
            plan.incomingIndex in 0 until source.mediaItemCount &&
            source.getMediaItemAt(plan.incomingIndex).mediaId == plan.incomingMediaId

    private fun queueMatches(
        target: ExoPlayer,
        source: ExoPlayer,
        plan: CrossfadePlan,
    ): Boolean {
        if (target.mediaItemCount != source.mediaItemCount) return false
        if (target.currentMediaItemIndex != plan.incomingIndex) return false
        for (index in 0 until source.mediaItemCount) {
            if (target.getMediaItemAt(index).mediaId != source.getMediaItemAt(index).mediaId) return false
        }
        return true
    }

    private fun ExoPlayer.mediaItems(): List<MediaItem> = List(mediaItemCount) { getMediaItemAt(it) }

    private fun ExoPlayer.sendMessageAt(
        mediaItemIndex: Int,
        positionMs: Long,
        action: () -> Unit,
    ): PlayerMessage =
        createMessage { _, _ -> action() }
            .setLooper(Looper.getMainLooper())
            .setPosition(mediaItemIndex, positionMs)
            .send()

    private fun progress(
        elapsedMs: Long,
        totalMs: Long,
    ): Float = if (totalMs <= 0L) 1f else (elapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)

    companion object {
        const val PREPARE_LEAD_MS = 10_000L
        private const val TAG = "Crossfade"
        private const val FRAME_MS = 25L
        private const val IDLE_FRAME_MS = 150L
    }
}
