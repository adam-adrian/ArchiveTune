/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.modules

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.RangedUri
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.db.entities.FormatEntity
import moe.rukamori.archivetune.di.DownloadCache
import moe.rukamori.archivetune.di.PlayerCache
import moe.rukamori.archivetune.storage.MAX_EXPECTED_MODULE_SEGMENTS
import moe.rukamori.archivetune.storage.MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY
import moe.rukamori.archivetune.storage.isModuleManifestCacheKey
import moe.rukamori.archivetune.utils.isLowDataModeActive
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.io.InterruptedIOException
import javax.inject.Inject
import javax.inject.Singleton

internal fun modulePlaybackCacheFlags(
    download: Boolean,
    offline: Boolean,
): Int = if (!download && !offline) CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR else 0

internal fun moduleSegmentCacheKeySuffix(uri: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(uri.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

@OptIn(UnstableApi::class)
internal fun extractExpectedHlsVodSegmentSuffixes(
    baseUri: String,
    hasEndTag: Boolean,
    segmentUrls: List<String>,
    initSegmentUrls: List<String> = emptyList(),
    hasSeparateAudioRenditions: Boolean = false,
    resolveUri: (String, String) -> String = UriUtil::resolve,
): Set<String> {
    if (!hasEndTag || hasSeparateAudioRenditions || segmentUrls.isEmpty()) return emptySet()
    val suffixes = LinkedHashSet<String>()
    for (url in initSegmentUrls.asSequence() + segmentUrls.asSequence()) {
        if (url.isBlank()) continue
        val resolved = resolveUri(baseUri, url)
        if (resolved.isNotBlank()) suffixes += moduleSegmentCacheKeySuffix(resolved)
    }
    return suffixes
}

@OptIn(UnstableApi::class)
internal fun extractExpectedHlsVodSegmentSuffixes(manifest: HlsManifest): Set<String> {
    val hasSeparateAudioRenditions = manifest.multivariantPlaylist?.audios?.any { it.url != null } == true
    val mediaPlaylist = manifest.mediaPlaylist
    val initUrls = mutableListOf<String>()
    val segmentUrls = mutableListOf<String>()
    for (segment in mediaPlaylist.segments) {
        if (segment.hasGapTag) continue
        segment.initializationSegment?.url?.takeIf(String::isNotBlank)?.let(initUrls::add)
        segment.url.takeIf(String::isNotBlank)?.let(segmentUrls::add)
    }
    return extractExpectedHlsVodSegmentSuffixes(
        baseUri = mediaPlaylist.baseUri,
        hasEndTag = mediaPlaylist.hasEndTag,
        segmentUrls = segmentUrls,
        initSegmentUrls = initUrls,
        hasSeparateAudioRenditions = hasSeparateAudioRenditions,
    )
}

internal data class DashVodPeriodTrack<T>(
    val baseUrls: List<String>,
    val initRef: T? = null,
    val indexRef: T? = null,
    val segmentRefs: List<T>,
)

internal fun <T> extractExpectedDashVodSegmentSuffixes(
    dynamic: Boolean,
    periods: List<DashVodPeriodTrack<T>>,
    resolveRef: (T, String) -> String,
): Set<String> {
    if (dynamic || periods.isEmpty()) return emptySet()
    val suffixes = LinkedHashSet<String>()
    for (period in periods) {
        val distinctBaseUrls = period.baseUrls.filter(String::isNotBlank).distinct()
        if (distinctBaseUrls.isEmpty() || period.segmentRefs.isEmpty()) return emptySet()

        fun resolveUnambiguous(ref: T): String? {
            val primary = resolveRef(ref, distinctBaseUrls[0])
            if (primary.isBlank()) return null
            if (distinctBaseUrls.size > 1 && distinctBaseUrls.drop(1).any { resolveRef(ref, it) != primary }) {
                return null
            }
            return primary
        }

        if (period.initRef != null) {
            val resolved = resolveUnambiguous(period.initRef) ?: return emptySet()
            suffixes += moduleSegmentCacheKeySuffix(resolved)
        }
        if (period.indexRef != null) {
            val resolved = resolveUnambiguous(period.indexRef) ?: return emptySet()
            suffixes += moduleSegmentCacheKeySuffix(resolved)
        }
        for (segmentRef in period.segmentRefs) {
            val resolved = resolveUnambiguous(segmentRef) ?: return emptySet()
            suffixes += moduleSegmentCacheKeySuffix(resolved)
            if (suffixes.size > MAX_EXPECTED_MODULE_SEGMENTS) return emptySet()
        }
    }
    if (suffixes.size > MAX_EXPECTED_MODULE_SEGMENTS) return emptySet()
    return suffixes
}

@OptIn(UnstableApi::class)
internal fun extractExpectedDashVodSegmentSuffixes(manifest: DashManifest): Set<String> {
    if (manifest.dynamic || manifest.periodCount <= 0) return emptySet()
    val periods = ArrayList<DashVodPeriodTrack<RangedUri>>(manifest.periodCount)
    var totalSegments = 0L
    for (periodIndex in 0 until manifest.periodCount) {
        val period = manifest.getPeriod(periodIndex)
        if (period.adaptationSets.any { it.type == C.TRACK_TYPE_VIDEO }) return emptySet()
        val audioSets =
            period.adaptationSets.filter { set ->
                set.type == C.TRACK_TYPE_AUDIO ||
                    (
                        set.type == C.TRACK_TYPE_UNKNOWN &&
                            set.representations.isNotEmpty() &&
                            set.representations.all { rep ->
                                MimeTypes.isAudio(rep.format.sampleMimeType) ||
                                    MimeTypes.isAudio(rep.format.containerMimeType)
                            }
                    )
            }
        if (audioSets.size != 1 || audioSets[0].representations.size != 1) return emptySet()
        val rep = audioSets[0].representations[0]
        val index = rep.index ?: return emptySet()
        val periodDurationUs = manifest.getPeriodDurationUs(periodIndex)
        val segmentCount = index.getSegmentCount(periodDurationUs)
        if (segmentCount <= 0L || segmentCount > MAX_EXPECTED_MODULE_SEGMENTS) return emptySet()
        totalSegments += segmentCount
        if (totalSegments > MAX_EXPECTED_MODULE_SEGMENTS) return emptySet()

        val firstSegmentNum = index.getFirstSegmentNum()
        val segmentRefs = ArrayList<RangedUri>(segmentCount.toInt())
        for (offset in 0L until segmentCount) {
            segmentRefs += index.getSegmentUrl(firstSegmentNum + offset) ?: return emptySet()
        }
        periods +=
            DashVodPeriodTrack(
                baseUrls = rep.baseUrls.map { it.url },
                initRef = rep.initializationUri,
                indexRef = rep.indexUri,
                segmentRefs = segmentRefs,
            )
    }
    return extractExpectedDashVodSegmentSuffixes(manifest.dynamic, periods) { ref, base ->
        ref.resolveUriString(base)
    }
}

@OptIn(UnstableApi::class)
internal fun recordExpectedModuleSegmentSuffixes(
    playerCache: Cache,
    cacheKey: String,
    expectedSuffixes: Set<String>,
    mediaPlaylistBaseUri: String? = null,
    rootStreamUrl: String? = null,
    shouldWriteToCache: () -> Boolean,
): Boolean {
    if (!shouldWriteToCache() || expectedSuffixes.isEmpty()) return false
    return try {
        var targetManifestKey: String? = null
        var latestTimestamp = Long.MIN_VALUE
        for (candidate in playerCache.keys) {
            if (!isModuleManifestCacheKey(candidate, cacheKey)) continue
            val spans = playerCache.getCachedSpans(candidate)
            if (spans.none { it.length > 0L }) continue
            val touchTimestamp = spans.maxOfOrNull { it.lastTouchTimestamp } ?: Long.MIN_VALUE
            if (
                targetManifestKey == null ||
                touchTimestamp > latestTimestamp ||
                (touchTimestamp == latestTimestamp && candidate > targetManifestKey)
            ) {
                targetManifestKey = candidate
                latestTimestamp = touchTimestamp
            }
        }
        val manifestKey = targetManifestKey ?: return false

        val allSuffixes = LinkedHashSet<String>()
        if (!mediaPlaylistBaseUri.isNullOrBlank() && mediaPlaylistBaseUri != rootStreamUrl) {
            val variantSuffix = moduleSegmentCacheKeySuffix(mediaPlaylistBaseUri)
            val variantKey = "$cacheKey:$variantSuffix"
            if (playerCache.getCachedSpans(variantKey).any { it.length > 0L }) {
                allSuffixes += variantSuffix
            }
        }
        allSuffixes.addAll(expectedSuffixes)
        if (allSuffixes.isEmpty() || allSuffixes.size > MAX_EXPECTED_MODULE_SEGMENTS) return false

        val encoded = allSuffixes.joinToString(",")
        val existing = playerCache.getContentMetadata(manifestKey).get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, "")
        if (existing == encoded) return true
        if (!shouldWriteToCache()) return false

        playerCache.applyContentMetadataMutations(
            manifestKey,
            ContentMetadataMutations().set(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, encoded),
        )
        true
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }
}

@Singleton
class ModuleMediaStorage @Inject constructor(
    @ApplicationContext private val context: Context,
    @PlayerCache private val playerCache: Cache,
    @DownloadCache private val downloadCache: Cache,
    private val database: MusicDatabase,
    private val resolver: ResolveModuleAudioUseCase,
    private val bindings: ModuleDownloadRepository,
) {
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = ModuleNetworkPolicy.client(streaming = true).newBuilder().retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val initial = chain.call().request().url
            val request = chain.request()
            chain.proceed(if (request.url.host != initial.host || request.url.port != initial.port || request.url.scheme != initial.scheme)
                request.newBuilder().removeHeader("Authorization").removeHeader("Cookie").removeHeader("Proxy-Authorization").build() else request)
        }.build()

    fun mediaSource(
        item: MediaItem,
        selection: ModuleAudioSelection,
        offline: Boolean,
        shouldWriteToCache: () -> Boolean = { !context.isLowDataModeActive() },
    ): MediaSource {
        val providerItem = item.buildUpon().setUri(selection.stream.url).setMimeType(selection.stream.mimeType)
            .setCustomCacheKey(if (segmented(selection)) null else selection.cacheKey).build()
        val dataSourceFactory =
            if (offline) {
                cacheFactory(selection, download = true, offline = true, allowCacheWrite = false)
            } else {
                playbackDataSourceFactory(selection, shouldWriteToCache)
            }
        return DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory)
            .createMediaSource(providerItem)
    }

    fun downloader(request: DownloadRequest, selection: ModuleAudioSelection): Downloader {
        val providerRequest = DownloadRequest.Builder(request.id, android.net.Uri.parse(selection.stream.url))
            .setMimeType(selection.stream.mimeType).setData(request.data)
            .setCustomCacheKey(if (segmented(selection)) null else selection.cacheKey).build()
        return DefaultDownloaderFactory(cacheFactory(selection, download = true, offline = false, allowCacheWrite = true), Executor { it.run() })
            .createDownloader(providerRequest)
    }

    fun remove(selection: ModuleAudioSelection) {
        downloadCache.keys.filter { it == selection.cacheKey || it.startsWith(selection.cacheKey + ":") }.forEach(downloadCache::removeResource)
    }

    suspend fun record(selection: ModuleAudioSelection) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val learned = getFormatByIdBlocking(selection.originalId)
                ?.takeIf { it.sourceId == selection.module.id && it.streamVariant == selection.stream.variant }
            upsert(FormatEntity(selection.originalId, -1, selection.stream.mimeType, selection.stream.codecs,
                selection.stream.bitrate, selection.stream.sampleRate ?: learned?.sampleRate,
                selection.stream.contentLength.takeIf { it > 0 } ?: learned?.contentLength ?: 0L, null, null, null,
                listOf(selection.module.manifest.name, selection.stream.upstreamProvider).filter(String::isNotBlank)
                    .distinct().joinToString(" \u00b7 "), selection.module.id, selection.stream.variant))
        }
    }

    @OptIn(UnstableApi::class)
    suspend fun recordExpectedSegmentedManifest(
        selection: ModuleAudioSelection,
        manifest: Any,
        shouldWriteToCache: () -> Boolean,
    ) {
        if (!segmented(selection) || !shouldWriteToCache()) return
        withContext(Dispatchers.IO) {
            val expectedSuffixes: Set<String>
            val mediaPlaylistBaseUri: String?
            when (manifest) {
                is HlsManifest -> {
                    expectedSuffixes = extractExpectedHlsVodSegmentSuffixes(manifest)
                    mediaPlaylistBaseUri = manifest.mediaPlaylist.baseUri
                }

                is DashManifest -> {
                    expectedSuffixes = extractExpectedDashVodSegmentSuffixes(manifest)
                    mediaPlaylistBaseUri = null
                }

                else -> return@withContext
            }
            if (expectedSuffixes.isEmpty()) return@withContext
            recordExpectedModuleSegmentSuffixes(
                playerCache = playerCache,
                cacheKey = selection.cacheKey,
                expectedSuffixes = expectedSuffixes,
                mediaPlaylistBaseUri = mediaPlaylistBaseUri,
                rootStreamUrl = selection.stream.url,
                shouldWriteToCache = shouldWriteToCache,
            )
        }
    }

    private fun cacheFactory(
        selection: ModuleAudioSelection,
        download: Boolean,
        offline: Boolean,
        allowCacheWrite: Boolean,
    ): CacheDataSource.Factory {
        val session = StreamSession(selection, download && !offline)
        val keyFactory = cacheKeyFactory(selection, session, offline)
        val upstreamFactory = if (offline) null else createUpstreamDataSourceFactory(selection, session)
        val canWrite = allowCacheWrite && !offline && (download || !context.isLowDataModeActive())
        return createCacheDataSourceFactory(
            cache = if (download) downloadCache else playerCache,
            keyFactory = keyFactory,
            upstreamFactory = upstreamFactory,
            allowCacheWrite = canWrite,
            flags = modulePlaybackCacheFlags(download = download, offline = offline),
        )
    }

    private fun playbackDataSourceFactory(
        selection: ModuleAudioSelection,
        shouldWriteToCache: () -> Boolean,
    ): DataSource.Factory {
        val session = StreamSession(selection, persist = false)
        val keyFactory = cacheKeyFactory(selection, session, offline = false)
        val upstreamFactory = createUpstreamDataSourceFactory(selection, session)
        val playbackFlags = modulePlaybackCacheFlags(download = false, offline = false)
        val writableFactory =
            createCacheDataSourceFactory(
                cache = playerCache,
                keyFactory = keyFactory,
                upstreamFactory = upstreamFactory,
                allowCacheWrite = true,
                flags = playbackFlags,
            )
        val readOnlyFactory =
            createCacheDataSourceFactory(
                cache = playerCache,
                keyFactory = keyFactory,
                upstreamFactory = upstreamFactory,
                allowCacheWrite = false,
                flags = playbackFlags,
            )
        return DataSource.Factory {
            DynamicWritePolicyDataSource(
                writableFactory = writableFactory,
                readOnlyFactory = readOnlyFactory,
                shouldWriteToCache = shouldWriteToCache,
            )
        }
    }

    private fun cacheKeyFactory(
        selection: ModuleAudioSelection,
        session: StreamSession,
        offline: Boolean,
    ): CacheKeyFactory =
        CacheKeyFactory { dataSpec ->
            if (!segmented(selection)) {
                selection.cacheKey
            } else if (session.isRoot(dataSpec.uri.toString())) {
                session.manifestCacheKey(renew = !offline)
            } else {
                "${selection.cacheKey}:${moduleSegmentCacheKeySuffix(dataSpec.uri.toString())}"
            }
        }

    private fun createUpstreamDataSourceFactory(
        selection: ModuleAudioSelection,
        session: StreamSession,
    ): DataSource.Factory {
        val permitted = selection.stream.allowedDomains.takeIf { it.isNotEmpty() }?.let { domains ->
            val policy = ModuleNetworkPermissions(domains)
            client.newBuilder().cookieJar(moduleStreamCookieJar(context, selection.module.id)).addNetworkInterceptor { chain ->
                try { policy.requireAllowed(chain.request().url.toString()) }
                catch (error: ModuleException) { throw java.io.IOException("Module network permission denied", error) }
                chain.proceed(chain.request())
            }.build()
        } ?: client
        val network = OkHttpDataSource.Factory(permitted)
        return ResolvingDataSource.Factory(DataSource.Factory {
            InlineManifestDataSource(network, session::manifest)
        }, session::resolve)
    }

    private fun createCacheDataSourceFactory(
        cache: Cache,
        keyFactory: CacheKeyFactory,
        upstreamFactory: DataSource.Factory?,
        allowCacheWrite: Boolean,
        flags: Int,
    ): CacheDataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setCacheKeyFactory(keyFactory)
            .setFlags(flags)
            .apply {
                setUpstreamDataSourceFactory(upstreamFactory)
                if (!allowCacheWrite) {
                    setCacheWriteDataSinkFactory(null)
                }
            }

    private inner class StreamSession(private val initial: ModuleAudioSelection, private val persist: Boolean) {
        @Volatile private var current = initial
        private val lock = Any()
        private var refresh: CompletableFuture<ModuleAudioSelection>? = null
        private var consumers = 0

        fun isRoot(url: String): Boolean = url == initial.stream.url || url == current.stream.url

        fun manifest(url: String): ByteArray? = if (isRoot(url)) current.stream.inlineManifest?.toByteArray(Charsets.UTF_8) else null

        fun manifestCacheKey(renew: Boolean): String {
            val selected = if (renew && current.stream.inlineManifest != null && current.stream.expiresAtMs <= System.currentTimeMillis() + 5_000) renewed() else current
            val inline = selected.stream.inlineManifest ?: return "${initial.cacheKey}:manifest"
            val digest = MessageDigest.getInstance("SHA-256").digest(inline.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return "${initial.cacheKey}:manifest:$digest"
        }

        fun resolve(spec: DataSpec): DataSpec {
            val root = isRoot(spec.uri.toString())
            val selected = if (root && current.stream.expiresAtMs <= System.currentTimeMillis() + 5_000) renewed() else current
            return spec.buildUpon().apply {
                if (root) setUri(selected.stream.url)
                setHttpRequestHeaders(spec.httpRequestHeaders + selected.stream.headers)
            }.build()
        }

        private fun renewed(): ModuleAudioSelection {
            val lease = synchronized(lock) {
                if (current.stream.expiresAtMs > System.currentTimeMillis() + 5_000) return current
                val future = refresh?.takeUnless { it.isCompletedExceptionally || it.isCancelled } ?: owner.future {
                    val next = withTimeout(15_000) { resolver.refresh(current) }
                    currentCoroutineContext().ensureActive()
                    if (persist) bindings.put(next)
                    currentCoroutineContext().ensureActive()
                    current = next
                    next
                }.also { refresh = it }
                consumers++
                future
            }
            return try { lease.get() }
            catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Module stream refresh interrupted").apply { initCause(error) }
            } catch (error: ExecutionException) {
                throw java.io.IOException("Module stream refresh failed", error.cause ?: error)
            } finally {
                synchronized(lock) {
                    consumers--
                    if (consumers == 0) {
                        if (!lease.isDone) lease.cancel(true)
                        if (refresh === lease) refresh = null
                    }
                }
            }
        }
    }

    private fun segmented(selection: ModuleAudioSelection): Boolean = selection.stream.mimeType.substringBefore(';').lowercase(java.util.Locale.ROOT) in
        listOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml")
}

private class InlineManifestDataSource(
    private val network: DataSource.Factory,
    private val manifest: (String) -> ByteArray?,
) : DataSource {
    private var active: DataSource? = null
    private val listeners = ArrayList<TransferListener>()
    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in listeners) { listeners.add(transferListener); active?.addTransferListener(transferListener) }
    }
    override fun open(dataSpec: DataSpec): Long {
        check(active == null)
        val source = manifest(dataSpec.uri.toString())?.let(::ByteArrayDataSource) ?: network.createDataSource()
        active = source
        listeners.forEach(source::addTransferListener)
        return source.open(dataSpec)
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(active).read(buffer, offset, length)
    override fun getUri(): android.net.Uri? = active?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()
    override fun close() { val source = active; active = null; source?.close() }
}

internal class DynamicWritePolicyDataSource(
    private val writableFactory: DataSource.Factory,
    private val readOnlyFactory: DataSource.Factory,
    private val shouldWriteToCache: () -> Boolean,
) : DataSource {
    private var writableSource: DataSource? = null
    private var readOnlySource: DataSource? = null
    private var active: DataSource? = null
    private val listeners = ArrayList<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in listeners) {
            listeners.add(transferListener)
            writableSource?.addTransferListener(transferListener)
            readOnlySource?.addTransferListener(transferListener)
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        check(active == null)
        val source =
            if (shouldWriteToCache()) {
                writableSource ?: writableFactory.createDataSource().also { created ->
                    listeners.forEach(created::addTransferListener)
                    writableSource = created
                }
            } else {
                readOnlySource ?: readOnlyFactory.createDataSource().also { created ->
                    listeners.forEach(created::addTransferListener)
                    readOnlySource = created
                }
            }
        active = source
        return source.open(dataSpec)
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = checkNotNull(active).read(buffer, offset, length)

    override fun getUri(): android.net.Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()

    override fun close() {
        val source = active
        active = null
        source?.close()
    }
}
