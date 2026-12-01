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
import moe.rukamori.archivetune.di.moduleCacheKeyRoot

internal const val MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY = "custom_archivetune_module_expected_keys"
internal const val MAX_EXPECTED_MODULE_SEGMENTS = 4_096

internal fun isModuleManifestCacheKey(
    key: String,
    familyRoot: String,
): Boolean {
    if (moduleCacheKeyRoot(familyRoot) != familyRoot) return false
    val manifestPrefix = "$familyRoot:manifest"
    return key == manifestPrefix || key.startsWith("$manifestPrefix:")
}

internal fun parseExpectedModuleSegmentSuffixes(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    val parts = raw.split(',')
    if (parts.isEmpty() || parts.size > MAX_EXPECTED_MODULE_SEGMENTS) return emptyList()
    if (parts.any { token -> token.isEmpty() || ':' in token || token.any(Char::isWhitespace) }) {
        return emptyList()
    }
    return parts
}

private fun segmentedModuleFamilyRoot(key: String): String? {
    val root = moduleCacheKeyRoot(key) ?: return null
    return root.takeIf { key != it }
}

@Immutable
data class SongCacheBreakdown(
    val completeBytes: Long = 0L,
    val partialBytes: Long = 0L,
    val clearablePartialBytes: Long = 0L,
    val clearablePartialKeys: List<String> = emptyList(),
) {
    val totalBytes: Long get() = completeBytes + partialBytes
}

@OptIn(UnstableApi::class)
private fun cachedBytesForKey(
    playerCache: Cache,
    key: String,
): Long {
    val spans = runCatching { playerCache.getCachedSpans(key) }.getOrNull().orEmpty()
    return spans.sumOf { span -> span.length.coerceAtLeast(0L) }
}

@OptIn(UnstableApi::class)
private fun latestTouchTimestampForKey(
    playerCache: Cache,
    key: String,
): Long {
    val spans = runCatching { playerCache.getCachedSpans(key) }.getOrNull().orEmpty()
    return spans.maxOfOrNull { it.lastTouchTimestamp } ?: Long.MIN_VALUE
}

@OptIn(UnstableApi::class)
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
internal fun isSegmentedModuleFamilyComplete(
    playerCache: Cache,
    familyRoot: String,
    familyKeys: Collection<String>,
): Boolean {
    if (familyKeys.isEmpty()) return false
    if (!familyKeys.all { key -> isSongCacheKeyComplete(playerCache, key) }) return false
    val latestManifestKey =
        familyKeys
            .filter { isModuleManifestCacheKey(it, familyRoot) }
            .maxWithOrNull(compareBy<String>({ latestTouchTimestampForKey(playerCache, it) }, { it }))
            ?: return false
    val rawExpected =
        runCatching {
            playerCache.getContentMetadata(latestManifestKey).get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, "")
        }.getOrDefault("")
    val expectedSuffixes = parseExpectedModuleSegmentSuffixes(rawExpected)
    if (expectedSuffixes.isEmpty()) return false
    return expectedSuffixes.all { suffix ->
        isSongCacheKeyComplete(playerCache, "$familyRoot:$suffix")
    }
}

@OptIn(UnstableApi::class)
internal fun isSongCacheKeyClearablePartial(
    playerCache: Cache,
    key: String,
    protectedKeys: Set<String> = emptySet(),
): Boolean {
    if (matchesProtectedCacheKey(key, protectedKeys)) return false
    if (cachedBytesForKey(playerCache, key) <= 0L) return false
    val familyRoot = segmentedModuleFamilyRoot(key) ?: return !isSongCacheKeyComplete(playerCache, key)
    if (matchesProtectedCacheKey(familyRoot, protectedKeys)) return false
    val familyKeys =
        runCatching { playerCache.keys.toList() }
            .getOrNull()
            .orEmpty()
            .filter { candidate ->
                segmentedModuleFamilyRoot(candidate) == familyRoot &&
                    cachedBytesForKey(playerCache, candidate) > 0L
            }
    if (key !in familyKeys) return false
    if (familyKeys.any { matchesProtectedCacheKey(it, protectedKeys) }) return false
    return !isSegmentedModuleFamilyComplete(playerCache, familyRoot, familyKeys)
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
    val segmentedFamilies = linkedMapOf<String, MutableList<Pair<String, Long>>>()

    for (key in keys) {
        val cachedBytes = cachedBytesForKey(playerCache, key)
        if (cachedBytes <= 0L) continue

        val familyRoot = segmentedModuleFamilyRoot(key)
        if (familyRoot != null) {
            segmentedFamilies.getOrPut(familyRoot) { mutableListOf() }.add(key to cachedBytes)
            continue
        }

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

    for ((familyRoot, entries) in segmentedFamilies) {
        val familyKeys = entries.map { it.first }
        val familyBytes = entries.sumOf { it.second }
        if (isSegmentedModuleFamilyComplete(playerCache, familyRoot, familyKeys)) {
            completeBytes += familyBytes
        } else {
            partialBytes += familyBytes
            val familyProtected =
                matchesProtectedCacheKey(familyRoot, protectedKeys) ||
                    familyKeys.any { matchesProtectedCacheKey(it, protectedKeys) }
            if (!familyProtected) {
                clearablePartialBytes += familyBytes
                clearablePartialKeys += familyKeys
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
