/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import kotlinx.coroutines.CancellationException
import moe.rukamori.archivetune.di.matchesProtectedCacheKey

@OptIn(UnstableApi::class)
internal class PlayerCacheDuplicateEvictor(
    private val playerCache: Cache,
    private val isDownloadCompleted: (String) -> Boolean,
    private val scheduleEviction: (String) -> Unit,
    private val onEvictionFailure: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var activePlaybackMediaIds: Set<String> = emptySet()
    private val pendingPlayerCacheEvictions = mutableSetOf<String>()

    fun setActivePlaybackMediaId(mediaId: String?) {
        setActivePlaybackMediaIds(if (mediaId.isNullOrEmpty()) emptySet() else setOf(mediaId))
    }

    fun setActivePlaybackMediaIds(mediaIds: Set<String>) {
        val normalized = mediaIds.filterTo(LinkedHashSet()) { it.isNotEmpty() }
        val candidatesToEvict =
            synchronized(lock) {
                if (activePlaybackMediaIds == normalized) return
                activePlaybackMediaIds = normalized
                val ready = pendingPlayerCacheEvictions.filter { it !in activePlaybackMediaIds }
                ready.forEach(pendingPlayerCacheEvictions::remove)
                ready
            }
        for (candidateId in candidatesToEvict) {
            if (isDownloadCompleted(candidateId)) {
                scheduleEviction(candidateId)
            }
        }
    }

    fun onDownloadCompleted(mediaId: String) {
        val shouldSchedule =
            synchronized(lock) {
                if (mediaId in activePlaybackMediaIds) {
                    pendingPlayerCacheEvictions += mediaId
                    false
                } else {
                    pendingPlayerCacheEvictions.remove(mediaId)
                    true
                }
            }
        if (shouldSchedule) {
            scheduleEviction(mediaId)
        }
    }

    fun onDownloadRemoved(mediaId: String) {
        synchronized(lock) {
            pendingPlayerCacheEvictions.remove(mediaId)
        }
    }

    fun evictIfEligible(
        mediaId: String,
        extraCacheKeys: Set<String> = emptySet(),
        cachedKeysSnapshot: Collection<String>? = null,
    ): Boolean {
        if (!isEligibleToEvict(mediaId)) return false
        val normalizedExtraKeys = extraCacheKeys.filterTo(LinkedHashSet()) { it.isNotEmpty() }
        if (normalizedExtraKeys.isEmpty()) {
            return try {
                if (playerCache.getCachedSpans(mediaId).isEmpty()) {
                    false
                } else if (!isEligibleToEvict(mediaId)) {
                    false
                } else {
                    playerCache.removeResource(mediaId)
                    true
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                onEvictionFailure(mediaId, exception)
                false
            }
        }
        val keysToEvict =
            try {
                LinkedHashSet<String>().apply {
                    if (playerCache.getCachedSpans(mediaId).isNotEmpty()) {
                        add(mediaId)
                    }
                    val keysToScan =
                        cachedKeysSnapshot
                            ?: if (playerCache.cacheSpace > 0L) {
                                playerCache.keys.toList()
                            } else {
                                emptyList()
                            }
                    for (key in keysToScan) {
                        if (matchesProtectedCacheKey(key, normalizedExtraKeys)) {
                            add(key)
                        }
                    }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                onEvictionFailure(mediaId, exception)
                return false
            }
        var evictedAny = false
        for (key in keysToEvict) {
            if (!isEligibleToEvict(mediaId)) break
            try {
                if (playerCache.getCachedSpans(key).isNotEmpty() && isEligibleToEvict(mediaId)) {
                    playerCache.removeResource(key)
                    evictedAny = true
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                onEvictionFailure(mediaId, exception)
            }
        }
        return evictedAny
    }

    private fun isEligibleToEvict(mediaId: String): Boolean {
        if (!isDownloadCompleted(mediaId)) return false
        synchronized(lock) {
            if (mediaId in activePlaybackMediaIds) {
                pendingPlayerCacheEvictions += mediaId
                return false
            }
        }
        return true
    }
}
