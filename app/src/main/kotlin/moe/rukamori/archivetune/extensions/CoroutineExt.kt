/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.extensions

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

fun <T> Flow<T>.collect(
    scope: CoroutineScope,
    action: suspend (value: T) -> Unit,
) {
    scope.launch {
        collect(action)
    }
}

fun <T> Flow<T>.collectLatest(
    scope: CoroutineScope,
    action: suspend (value: T) -> Unit,
) {
    scope.launch {
        collectLatest(action)
    }
}

internal fun Flow<Unit>.coalesceWithinWindow(windowMillis: Long): Flow<Unit> =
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

val SilentHandler = CoroutineExceptionHandler { _, _ -> }
