/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.storage

import androidx.compose.runtime.Immutable
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import moe.rukamori.archivetune.di.matchesProtectedCacheKey

@Immutable
data class SongCacheBreakdown(
    val completeBytes: Long = 0L,
    val partialBytes: Long = 0L,
    val clearablePartialBytes: Long = 0L,
    val clearablePartialKeys: List<String> = emptyList(),
) {
    val totalBytes: Long get() = completeBytes + partialBytes
}

private fun isSongCacheKeyComplete(
    playerCache: Cache,
    key: String,
): Boolean {
    val contentLength =
        runCatching {
            ContentMetadata.getContentLength(playerCache.getContentMetadata(key))
        }.getOrDefault(-1L)
    return contentLength > 0L &&
        runCatching { playerCache.isCached(key, 0L, contentLength) }.getOrDefault(false)
}

@OptIn(UnstableApi::class)
internal fun isSongCacheKeyClearablePartial(
    playerCache: Cache,
    key: String,
    protectedKeys: Set<String> = emptySet(),
): Boolean {
    if (matchesProtectedCacheKey(key, protectedKeys)) return false
    val spans = runCatching { playerCache.getCachedSpans(key) }.getOrNull().orEmpty()
    val cachedBytes = spans.sumOf { span -> span.length.coerceAtLeast(0L) }
    if (cachedBytes <= 0L) return false
    return !isSongCacheKeyComplete(playerCache, key)
}

@OptIn(UnstableApi::class)
internal fun inspectSongCache(
    playerCache: Cache,
    protectedKey: String?,
): SongCacheBreakdown =
    inspectSongCache(
        playerCache = playerCache,
        protectedKeys = if (protectedKey.isNullOrEmpty()) emptySet() else setOf(protectedKey),
    )

@OptIn(UnstableApi::class)
internal fun inspectSongCache(
    playerCache: Cache,
    protectedKeys: Set<String> = emptySet(),
): SongCacheBreakdown {
    val keys = runCatching { playerCache.keys.toList() }.getOrNull().orEmpty()
    var completeBytes = 0L
    var partialBytes = 0L
    var clearablePartialBytes = 0L
    val clearablePartialKeys = mutableListOf<String>()

    for (key in keys) {
        val spans = runCatching { playerCache.getCachedSpans(key) }.getOrNull().orEmpty()
        val cachedBytes = spans.sumOf { span -> span.length.coerceAtLeast(0L) }
        if (cachedBytes <= 0L) continue

        if (isSongCacheKeyComplete(playerCache, key)) {
            completeBytes += cachedBytes
        } else {
            partialBytes += cachedBytes
            if (!matchesProtectedCacheKey(key, protectedKeys)) {
                clearablePartialBytes += cachedBytes
                clearablePartialKeys += key
            }
        }
    }

    return SongCacheBreakdown(
        completeBytes = completeBytes,
        partialBytes = partialBytes,
        clearablePartialBytes = clearablePartialBytes,
        clearablePartialKeys = clearablePartialKeys,
    )
}
