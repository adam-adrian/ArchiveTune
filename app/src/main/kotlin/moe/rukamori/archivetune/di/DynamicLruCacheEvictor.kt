/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.di

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.TreeSet

const val UNLIMITED_PLAYER_CACHE_BYTES = -1L
private const val CACHE_BYTES_PER_MEGABYTE = 1024L * 1024L
internal const val MODULE_CACHE_KEY_PREFIX = "module:"

internal fun moduleCacheKeyRoot(key: String): String? {
    if (!key.startsWith(MODULE_CACHE_KEY_PREFIX)) return null
    val secondColon = key.indexOf(':', startIndex = MODULE_CACHE_KEY_PREFIX.length)
    val root = if (secondColon == -1) key else key.substring(0, secondColon)
    return root.takeIf { it.length > MODULE_CACHE_KEY_PREFIX.length }
}

internal fun matchesModuleCacheKeyFamily(
    key: String,
    moduleRoot: String,
): Boolean {
    if (moduleCacheKeyRoot(moduleRoot) != moduleRoot) {
        return false
    }
    if (key == moduleRoot) return true
    return key.length > moduleRoot.length &&
        key[moduleRoot.length] == ':' &&
        key.startsWith(moduleRoot)
}

internal fun matchesProtectedCacheKey(
    key: String,
    protectedKeys: Set<String>,
): Boolean {
    if (protectedKeys.isEmpty()) return false
    if (key in protectedKeys) return true
    if (!key.startsWith(MODULE_CACHE_KEY_PREFIX)) return false
    return protectedKeys.any { protected -> matchesModuleCacheKeyFamily(key, protected) }
}

fun cacheLimitMegabytesToMaxBytes(sizeMegabytes: Int): Long =
    when {
        sizeMegabytes < 0 -> UNLIMITED_PLAYER_CACHE_BYTES
        sizeMegabytes == 0 -> 0L
        else ->
            sizeMegabytes.toLong().coerceAtMost(Long.MAX_VALUE / CACHE_BYTES_PER_MEGABYTE) *
                CACHE_BYTES_PER_MEGABYTE
    }

@OptIn(UnstableApi::class)
class DynamicLruCacheEvictor(
    initialMaxBytes: Long,
) : CacheEvictor {
    @Volatile
    private var maxBytes: Long = initialMaxBytes

    @Volatile
    var protectedKeys: Set<String> = emptySet()
        private set

    private val protectedKeysLock = Any()

    val protectedKey: String?
        get() = protectedKeys.firstOrNull()

    private val defaultSession = SessionEvictor()

    private val _protectedKeyChanges =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val protectedKeyChanges: SharedFlow<Unit> = _protectedKeyChanges.asSharedFlow()

    fun setProtectedKey(key: String?) {
        setProtectedKeys(if (key.isNullOrEmpty()) emptySet() else setOf(key))
    }

    fun setProtectedKeys(keys: Set<String>) {
        val normalized = keys.filterTo(LinkedHashSet()) { it.isNotEmpty() }
        val changed =
            synchronized(protectedKeysLock) {
                if (protectedKeys == normalized) {
                    false
                } else {
                    protectedKeys = normalized
                    true
                }
            }
        if (changed) {
            _protectedKeyChanges.tryEmit(Unit)
        }
    }

    fun protectAdditionalKeyIfPresent(
        existingKey: String,
        additionalKey: String,
    ): Boolean {
        if (existingKey.isEmpty() || additionalKey.isEmpty()) return false
        val changed =
            synchronized(protectedKeysLock) {
                val current = protectedKeys
                if (existingKey !in current || additionalKey in current) {
                    false
                } else {
                    protectedKeys =
                        LinkedHashSet<String>(current.size + 1).apply {
                            addAll(current)
                            add(additionalKey)
                        }
                    true
                }
            }
        if (changed) {
            _protectedKeyChanges.tryEmit(Unit)
        }
        return changed
    }

    fun updateMaxBytes(newMaxBytes: Long) {
        maxBytes = newMaxBytes
    }

    fun updateMaxSizeMegabytes(sizeMegabytes: Int) {
        maxBytes = cacheLimitMegabytesToMaxBytes(sizeMegabytes)
    }

    fun createSessionEvictor(): CacheEvictor = SessionEvictor()

    override fun requiresCacheSpanTouches(): Boolean = defaultSession.requiresCacheSpanTouches()

    override fun onCacheInitialized() = defaultSession.onCacheInitialized()

    override fun onStartFile(
        cache: Cache,
        key: String,
        position: Long,
        length: Long,
    ) = defaultSession.onStartFile(cache, key, position, length)

    override fun onSpanAdded(
        cache: Cache,
        span: CacheSpan,
    ) = defaultSession.onSpanAdded(cache, span)

    override fun onSpanRemoved(
        cache: Cache,
        span: CacheSpan,
    ) = defaultSession.onSpanRemoved(cache, span)

    override fun onSpanTouched(
        cache: Cache,
        oldSpan: CacheSpan,
        newSpan: CacheSpan,
    ) = defaultSession.onSpanTouched(cache, oldSpan, newSpan)

    private inner class SessionEvictor : CacheEvictor {
        private val leastRecentlyUsed = TreeSet<CacheSpan>(::compareSpans)
        private var currentSize: Long = 0L

        override fun requiresCacheSpanTouches(): Boolean = true

        override fun onCacheInitialized() = Unit

        override fun onStartFile(
            cache: Cache,
            key: String,
            position: Long,
            length: Long,
        ) {
            if (length != C.LENGTH_UNSET.toLong()) {
                evictCache(cache, requiredSpace = length, writingKey = key)
            }
        }

        override fun onSpanAdded(
            cache: Cache,
            span: CacheSpan,
        ) {
            if (leastRecentlyUsed.add(span)) {
                currentSize += span.length
            }
            evictCache(cache, requiredSpace = 0L, writingKey = span.key)
        }

        override fun onSpanRemoved(
            cache: Cache,
            span: CacheSpan,
        ) {
            if (leastRecentlyUsed.remove(span)) {
                currentSize = (currentSize - span.length).coerceAtLeast(0L)
            }
        }

        override fun onSpanTouched(
            cache: Cache,
            oldSpan: CacheSpan,
            newSpan: CacheSpan,
        ) {
            onSpanRemoved(cache, oldSpan)
            onSpanAdded(cache, newSpan)
        }

        private fun evictCache(
            cache: Cache,
            requiredSpace: Long,
            writingKey: String,
        ) {
            val limit = maxBytes
            if (limit < 0L) return
            val activeKeys = protectedKeys
            val writingModuleRoot = moduleCacheKeyRoot(writingKey)
            val safeRequired = requiredSpace.coerceAtLeast(0L)
            while (exceedsLimit(currentSize, safeRequired, limit) && leastRecentlyUsed.isNotEmpty()) {
                val candidate =
                    leastRecentlyUsed.firstOrNull { span ->
                        !matchesProtectedCacheKey(span.key, activeKeys) &&
                            span.key != writingKey &&
                            (writingModuleRoot == null || !matchesModuleCacheKeyFamily(span.key, writingModuleRoot))
                    } ?: break
                val sizeBefore = leastRecentlyUsed.size
                cache.removeSpan(candidate)
                if (leastRecentlyUsed.size >= sizeBefore) {
                    break
                }
            }
        }

        private fun exceedsLimit(
            currentSize: Long,
            requiredSpace: Long,
            limit: Long,
        ): Boolean = requiredSpace > limit || currentSize > limit - requiredSpace

        private fun compareSpans(
            lhs: CacheSpan,
            rhs: CacheSpan,
        ): Int =
            when {
                lhs.lastTouchTimestamp < rhs.lastTouchTimestamp -> -1
                lhs.lastTouchTimestamp > rhs.lastTouchTimestamp -> 1
                else -> lhs.compareTo(rhs)
            }
    }
}

private data class TrimCandidate(
    val key: String,
    val lastTouchTimestamp: Long,
    val sizeBytes: Long,
)

@OptIn(UnstableApi::class)
internal fun trimCacheToBytes(
    cache: Cache,
    limitBytes: Long,
    protectedKey: String?,
    fallbackTotalBytes: () -> Long = { 0L },
    isCancelled: () -> Boolean = { false },
) {
    trimCacheToBytes(
        cache = cache,
        limitBytes = limitBytes,
        protectedKeys = if (protectedKey.isNullOrEmpty()) emptySet() else setOf(protectedKey),
        fallbackTotalBytes = fallbackTotalBytes,
        isCancelled = isCancelled,
    )
}

@OptIn(UnstableApi::class)
internal fun trimCacheToBytes(
    cache: Cache,
    limitBytes: Long,
    protectedKeys: Set<String> = emptySet(),
    fallbackTotalBytes: () -> Long = { 0L },
    isCancelled: () -> Boolean = { false },
) {
    if (limitBytes <= 0L || isCancelled()) return

    val currentSpace =
        try {
            when (cache) {
                is LazyCache<*> -> cache.cacheSpaceIfInitialized() ?: 0L
                else -> cache.cacheSpace
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            0L
        }
    if (isCancelled()) return

    var totalBytes = if (currentSpace > 0L) currentSpace else fallbackTotalBytes()
    if (totalBytes <= limitBytes || isCancelled()) return

    val keys =
        try {
            cache.keys
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return
        }

    val candidates = mutableListOf<TrimCandidate>()
    for (key in keys) {
        if (isCancelled()) return
        if (matchesProtectedCacheKey(key, protectedKeys)) continue
        val spans =
            try {
                cache.getCachedSpans(key)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                continue
            }
        if (spans.isEmpty()) continue
        val oldestTouch = spans.minOf { it.lastTouchTimestamp }
        val sizeBytes = spans.sumOf { it.length.coerceAtLeast(0L) }
        candidates += TrimCandidate(key = key, lastTouchTimestamp = oldestTouch, sizeBytes = sizeBytes)
    }
    candidates.sortWith(compareBy<TrimCandidate> { it.lastTouchTimestamp }.thenBy { it.key })

    for (candidate in candidates) {
        if (isCancelled() || totalBytes <= limitBytes) break
        val removed =
            try {
                cache.removeResource(candidate.key)
                true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                false
            }
        if (!removed) continue
        val remainingForKey =
            try {
                cache.getCachedSpans(candidate.key).sumOf { it.length.coerceAtLeast(0L) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                0L
            }
        val evictedBytes = (candidate.sizeBytes - remainingForKey).coerceAtLeast(0L)
        totalBytes = (totalBytes - evictedBytes).coerceAtLeast(0L)
    }
}
