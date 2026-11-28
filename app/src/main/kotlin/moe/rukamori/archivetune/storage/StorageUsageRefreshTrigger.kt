/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.storage

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal const val STORAGE_USAGE_REFRESH_DEBOUNCE_MILLIS = 250L

private fun Flow<Unit>.coalesceWithinWindow(windowMillis: Long): Flow<Unit> =
    channelFlow {
        val pending = AtomicBoolean(false)
        val wakeup = Channel<Unit>(Channel.CONFLATED)
        launch {
            try {
                collect {
                    pending.set(true)
                    wakeup.trySend(Unit)
                }
            } finally {
                wakeup.close()
            }
        }
        for (signal in wakeup) {
            if (windowMillis > 0L) {
                delay(windowMillis)
            }
            if (pending.getAndSet(false)) {
                send(Unit)
            }
        }
    }

internal fun observeStorageUsageRefreshTriggers(
    mediaCacheInvalidations: Flow<Unit>,
    canvasCacheInvalidations: Flow<Unit>,
    imageCacheInvalidations: Flow<Unit>,
    manualRefreshes: Flow<Unit>,
    debounceMillis: Long = STORAGE_USAGE_REFRESH_DEBOUNCE_MILLIS,
): Flow<Unit> =
    merge(
        flowOf(Unit),
        manualRefreshes,
        merge(
            mediaCacheInvalidations,
            canvasCacheInvalidations,
            imageCacheInvalidations,
        ).coalesceWithinWindow(debounceMillis),
    )
