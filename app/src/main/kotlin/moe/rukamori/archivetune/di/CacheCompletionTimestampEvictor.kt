/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.di

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import java.time.LocalDateTime
import java.time.ZoneId

internal const val PLAYER_CACHE_COMPLETED_AT_METADATA_KEY = "archivetune_cached_at_ms"

internal fun readPlayerCacheCompletedAtMs(metadata: ContentMetadata): Long? =
    metadata.get(PLAYER_CACHE_COMPLETED_AT_METADATA_KEY, -1L).takeIf { it > 0L }

internal fun isFullyCachedByContentMetadata(
    cache: Cache,
    key: String,
): Boolean {
    val contentLength =
        ContentMetadata
            .getContentLength(cache.getContentMetadata(key))
            .takeIf { it > 0L }
            ?: return false
    return cache.isCached(key, 0L, contentLength)
}

internal fun resolveCachedSongTimestampMs(
    cache: Cache,
    songId: String,
    fallbackDateDownload: LocalDateTime?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Long {
    val completedAtMs =
        runCatching {
            readPlayerCacheCompletedAtMs(cache.getContentMetadata(songId))
        }.getOrNull()
    if (completedAtMs != null) {
        return completedAtMs
    }

    val latestSpanTouchMs =
        runCatching {
            cache
                .getCachedSpans(songId)
                .asSequence()
                .filter { span -> span.isCached && span.lastTouchTimestamp > 0L }
                .maxOfOrNull { span -> span.lastTouchTimestamp }
        }.getOrNull()
    if (latestSpanTouchMs != null) {
        return latestSpanTouchMs
    }

    return fallbackDateDownload?.atZone(zoneId)?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE
}

/**
 * Stamps [PLAYER_CACHE_COMPLETED_AT_METADATA_KEY] in [Cache] metadata once a key covers its full
 * content length after startup initialization, clearing it if partial eviction breaks completeness.
 */
internal class CacheCompletionTimestampEvictor(
    private val delegate: CacheEvictor,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : CacheEvictor {
    @Volatile
    private var initialized = false

    override fun requiresCacheSpanTouches(): Boolean = delegate.requiresCacheSpanTouches()

    override fun onCacheInitialized() {
        delegate.onCacheInitialized()
        initialized = true
    }

    override fun onStartFile(
        cache: Cache,
        key: String,
        position: Long,
        length: Long,
    ) {
        delegate.onStartFile(cache, key, position, length)
    }

    override fun onSpanAdded(
        cache: Cache,
        span: CacheSpan,
    ) {
        delegate.onSpanAdded(cache, span)
        if (!initialized) return

        runCatching {
            val metadata = cache.getContentMetadata(span.key)
            if (readPlayerCacheCompletedAtMs(metadata) != null) return@runCatching
            val contentLength =
                ContentMetadata
                    .getContentLength(metadata)
                    .takeIf { it > 0L }
                    ?: return@runCatching
            if (!cache.isCached(span.key, 0L, contentLength)) return@runCatching
            val timestampMs = clockMs()
            if (timestampMs > 0L) {
                cache.applyContentMetadataMutations(
                    span.key,
                    ContentMetadataMutations().set(PLAYER_CACHE_COMPLETED_AT_METADATA_KEY, timestampMs),
                )
            }
        }
    }

    override fun onSpanRemoved(
        cache: Cache,
        span: CacheSpan,
    ) {
        delegate.onSpanRemoved(cache, span)
        if (!initialized) return

        runCatching {
            // Skip if SimpleCache removed the last span; writing metadata would resurrect CachedContent.
            if (cache.getCachedSpans(span.key).isEmpty()) return@runCatching
            val metadata = cache.getContentMetadata(span.key)
            if (readPlayerCacheCompletedAtMs(metadata) == null) return@runCatching
            if (!isFullyCachedByContentMetadata(cache, span.key)) {
                cache.applyContentMetadataMutations(
                    span.key,
                    ContentMetadataMutations().apply {
                        remove(PLAYER_CACHE_COMPLETED_AT_METADATA_KEY)
                    },
                )
            }
        }
    }

    override fun onSpanTouched(
        cache: Cache,
        oldSpan: CacheSpan,
        newSpan: CacheSpan,
    ) {
        delegate.onSpanTouched(cache, oldSpan, newSpan)
    }
}
