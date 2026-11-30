/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.modules

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadataMutations
import moe.rukamori.archivetune.cache.FakeCache
import moe.rukamori.archivetune.storage.MAX_EXPECTED_MODULE_SEGMENTS
import moe.rukamori.archivetune.storage.MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY
import moe.rukamori.archivetune.storage.inspectSongCache
import moe.rukamori.archivetune.storage.isSongCacheKeyClearablePartial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.URI

@OptIn(UnstableApi::class)
class ModuleMediaStorageWritePolicyTest {
    private enum class SourceKind { WRITABLE, READ_ONLY }

    private class RecordingDataSource(
        val kind: SourceKind,
        private val failFirstOpenToSimulateSeenCacheError: Boolean = false,
        private val headersOnOpen: Map<String, List<String>> = emptyMap(),
    ) : DataSource {
        val attachedListeners = mutableListOf<TransferListener>()
        val openedSpecs = mutableListOf<DataSpec>()
        var closedCount = 0
        var seenCacheError = false
            private set

        override fun addTransferListener(transferListener: TransferListener) {
            attachedListeners += transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            openedSpecs += dataSpec
            if (failFirstOpenToSimulateSeenCacheError && !seenCacheError) {
                seenCacheError = true
                throw IOException("Simulated first cache error before seenCacheError fallback")
            }
            return 128L
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int = 0

        override fun getUri(): Uri? = null

        override fun getResponseHeaders(): Map<String, List<String>> = headersOnOpen

        override fun close() {
            closedCount += 1
        }
    }

    @Test
    fun dynamicWritePolicyDataSource_lazilyReusesDelegatesAndForwardsListenersOnce() {
        val writableCreated = mutableListOf<RecordingDataSource>()
        val readOnlyCreated = mutableListOf<RecordingDataSource>()
        var allowWrite = true

        val writableFactory =
            DataSource.Factory {
                RecordingDataSource(SourceKind.WRITABLE).also(writableCreated::add)
            }
        val readOnlyFactory =
            DataSource.Factory {
                RecordingDataSource(SourceKind.READ_ONLY).also(readOnlyCreated::add)
            }

        val listenerA = dummyTransferListener()
        val listenerB = dummyTransferListener()
        val listenerC = dummyTransferListener()
        val dataSource =
            DynamicWritePolicyDataSource(
                writableFactory = writableFactory,
                readOnlyFactory = readOnlyFactory,
                shouldWriteToCache = { allowWrite },
            )
        dataSource.addTransferListener(listenerA)
        dataSource.addTransferListener(listenerA)

        val spec1 = allocateDummyDataSpec()
        assertEquals(128L, dataSource.open(spec1))
        assertEquals(1, writableCreated.size)
        assertTrue(readOnlyCreated.isEmpty())
        assertSame(spec1, writableCreated[0].openedSpecs[0])
        assertEquals(listOf(listenerA), writableCreated[0].attachedListeners)
        dataSource.close()

        // Second writable open reuses the same delegate instance.
        val spec2 = allocateDummyDataSpec()
        assertEquals(128L, dataSource.open(spec2))
        assertEquals(1, writableCreated.size)
        assertSame(spec2, writableCreated[0].openedSpecs[1])

        // Listener added while open forwards immediately to active writable delegate.
        dataSource.addTransferListener(listenerB)
        assertEquals(listOf(listenerA, listenerB), writableCreated[0].attachedListeners)
        dataSource.close()
        assertEquals(2, writableCreated[0].closedCount)

        // Policy toggles to false (e.g., 0 MB or crossfade write suppression); readOnly delegate created lazily & reused.
        allowWrite = false
        val spec3 = allocateDummyDataSpec()
        val spec4 = allocateDummyDataSpec()
        assertEquals(128L, dataSource.open(spec3))
        dataSource.close()
        assertEquals(128L, dataSource.open(spec4))
        assertEquals(1, readOnlyCreated.size)
        assertEquals(listOf(spec3, spec4), readOnlyCreated[0].openedSpecs)
        assertEquals(listOf(listenerA, listenerB), readOnlyCreated[0].attachedListeners)

        // Listener added later forwards to both already-instantiated delegates.
        dataSource.addTransferListener(listenerC)
        assertEquals(listOf(listenerA, listenerB, listenerC), writableCreated[0].attachedListeners)
        assertEquals(listOf(listenerA, listenerB, listenerC), readOnlyCreated[0].attachedListeners)
        dataSource.close()

        // Toggling back to writable still reuses the original writable delegate.
        allowWrite = true
        val spec5 = allocateDummyDataSpec()
        assertEquals(128L, dataSource.open(spec5))
        assertEquals(1, writableCreated.size)
        assertSame(spec5, writableCreated[0].openedSpecs[2])
        assertEquals(listOf(listenerA, listenerB, listenerC), writableCreated[0].attachedListeners)
        dataSource.close()
    }

    @Test
    fun dynamicWritePolicyDataSource_preservesDelegateAcrossErrorRetryAndKeepsMetadataUntilClose() {
        val errorHeaders = mapOf("x-module-debug" to listOf("upstream-hit"))
        val writableCreated = mutableListOf<RecordingDataSource>()
        val readOnlyCreated = mutableListOf<RecordingDataSource>()

        val writableFactory =
            DataSource.Factory {
                RecordingDataSource(
                    kind = SourceKind.WRITABLE,
                    failFirstOpenToSimulateSeenCacheError = true,
                    headersOnOpen = errorHeaders,
                ).also(writableCreated::add)
            }
        val readOnlyFactory =
            DataSource.Factory {
                RecordingDataSource(SourceKind.READ_ONLY).also(readOnlyCreated::add)
            }

        val dataSource =
            DynamicWritePolicyDataSource(
                writableFactory = writableFactory,
                readOnlyFactory = readOnlyFactory,
                shouldWriteToCache = { true },
            )

        try {
            dataSource.open(allocateDummyDataSpec())
            fail("Expected simulated first cache IOException")
        } catch (_: IOException) {
            // Expected
        }
        assertEquals(1, writableCreated.size)
        assertTrue(writableCreated[0].seenCacheError)
        // StatsDataSource reads responseHeaders/uri before calling close() in finally.
        assertEquals(errorHeaders, dataSource.responseHeaders)
        assertEquals(0, writableCreated[0].closedCount)

        dataSource.close()
        assertEquals(1, writableCreated[0].closedCount)
        assertTrue(dataSource.responseHeaders.isEmpty())

        // Retry reuses the same delegate where seenCacheError is true and succeeds without recreating it.
        val spec2 = allocateDummyDataSpec()
        assertEquals(128L, dataSource.open(spec2))
        assertEquals(1, writableCreated.size)
        assertSame(spec2, writableCreated[0].openedSpecs[1])
        dataSource.close()
        assertEquals(2, writableCreated[0].closedCount)
        assertTrue(readOnlyCreated.isEmpty())
    }

    @Test
    fun modulePlaybackCacheFlags_ignoresCacheErrorsOnlyForOnlineStreaming() {
        assertEquals(
            CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
            modulePlaybackCacheFlags(download = false, offline = false),
        )
        assertEquals(0, modulePlaybackCacheFlags(download = true, offline = false))
        assertEquals(0, modulePlaybackCacheFlags(download = false, offline = true))
        assertEquals(0, modulePlaybackCacheFlags(download = true, offline = true))
        assertFalse(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR == 0)
    }

    @Test
    fun extractExpectedHlsVodSegmentSuffixes_resolvesInitAndMediaSegmentsAndDeduplicates() {
        val baseUri = "https://cdn.example.com/audio/track1/index.m3u8"
        val suffixes =
            extractExpectedHlsVodSegmentSuffixes(
                baseUri = baseUri,
                hasEndTag = true,
                initSegmentUrls = listOf("init.mp4", "init.mp4"),
                segmentUrls = listOf("seg1.m4s", "https://cdn.example.com/audio/track1/seg2.m4s", "seg1.m4s"),
                resolveUri = { base, ref -> URI.create(base).resolve(ref).toString() },
            )

        assertEquals(
            setOf(
                moduleSegmentCacheKeySuffix("https://cdn.example.com/audio/track1/init.mp4"),
                moduleSegmentCacheKeySuffix("https://cdn.example.com/audio/track1/seg1.m4s"),
                moduleSegmentCacheKeySuffix("https://cdn.example.com/audio/track1/seg2.m4s"),
            ),
            suffixes,
        )
    }

    @Test
    fun extractExpectedHlsVodSegmentSuffixes_returnsEmptyForLiveEmptyOrSeparateAudioRenditions() {
        assertTrue(
            extractExpectedHlsVodSegmentSuffixes(
                baseUri = "https://cdn.example.com/live/index.m3u8",
                hasEndTag = false,
                segmentUrls = listOf("seg1.ts"),
            ).isEmpty(),
        )
        assertTrue(
            extractExpectedHlsVodSegmentSuffixes(
                baseUri = "https://cdn.example.com/vod/index.m3u8",
                hasEndTag = true,
                segmentUrls = emptyList(),
            ).isEmpty(),
        )
        assertTrue(
            extractExpectedHlsVodSegmentSuffixes(
                baseUri = "https://cdn.example.com/vod/master.m3u8",
                hasEndTag = true,
                segmentUrls = listOf("seg1.m4s"),
                hasSeparateAudioRenditions = true,
            ).isEmpty(),
        )
    }

    @Test
    fun recordExpectedModuleSegmentSuffixes_writesToNewestCachedManifestRespectsPolicyAndSkipsGhostWrites() {
        val root = "module:hlsmeta01"
        val oldManifest = "$root:manifest:old"
        val newManifest = "$root:manifest:new"
        val rootUrl = "https://cdn.example.com/master.m3u8"
        val variantUrl = "https://cdn.example.com/audio_high/index.m3u8"
        val expectedSuffixes = setOf("seg1", "seg2")

        // No manifest span cached -> must not create ghost metadata even when write is allowed.
        val emptyCache = FakeCache()
        assertFalse(
            recordExpectedModuleSegmentSuffixes(
                playerCache = emptyCache,
                cacheKey = root,
                expectedSuffixes = expectedSuffixes,
                shouldWriteToCache = { true },
            ),
        )
        assertEquals("", emptyCache.getContentMetadata("$root:manifest").get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, ""))

        // Policy disallows write (0 MB / Low Data / crossfade suppression) -> must skip cleanly.
        val disallowedCache = FakeCache().apply { putSpan(newManifest, 0L, 128L, lastTouchTimestamp = 200L) }
        assertFalse(
            recordExpectedModuleSegmentSuffixes(
                playerCache = disallowedCache,
                cacheKey = root,
                expectedSuffixes = expectedSuffixes,
                shouldWriteToCache = { false },
            ),
        )
        assertEquals("", disallowedCache.getContentMetadata(newManifest).get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, ""))

        // Exceeds MAX_EXPECTED_MODULE_SEGMENTS -> rejected safely.
        val hugeSuffixes = (1..(MAX_EXPECTED_MODULE_SEGMENTS + 1)).map { "s$it" }.toSet()
        assertFalse(
            recordExpectedModuleSegmentSuffixes(
                playerCache = disallowedCache,
                cacheKey = root,
                expectedSuffixes = hugeSuffixes,
                shouldWriteToCache = { true },
            ),
        )

        // Writes to newest cached manifest; includes variant sub-playlist suffix only when actually cached (excludes HTTP 302 baseUri).
        val multiCache =
            FakeCache().apply {
                putSpan(oldManifest, 0L, 100L, lastTouchTimestamp = 100L)
                putSpan(newManifest, 0L, 120L, lastTouchTimestamp = 200L)
            }
        // Variant baseUri not cached (e.g. HTTP 302 redirect) -> variant suffix omitted.
        assertTrue(
            recordExpectedModuleSegmentSuffixes(
                playerCache = multiCache,
                cacheKey = root,
                expectedSuffixes = expectedSuffixes,
                mediaPlaylistBaseUri = variantUrl,
                rootStreamUrl = rootUrl,
                shouldWriteToCache = { true },
            ),
        )
        assertEquals("seg1,seg2", multiCache.getContentMetadata(newManifest).get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, ""))
        assertEquals("", multiCache.getContentMetadata(oldManifest).get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, ""))

        // When multivariant sub-playlist key IS cached, its suffix is included idempotently.
        val variantSuffix = moduleSegmentCacheKeySuffix(variantUrl)
        multiCache.putSpan("$root:$variantSuffix", 0L, 90L, lastTouchTimestamp = 210L)
        assertTrue(
            recordExpectedModuleSegmentSuffixes(
                playerCache = multiCache,
                cacheKey = root,
                expectedSuffixes = expectedSuffixes,
                mediaPlaylistBaseUri = variantUrl,
                rootStreamUrl = rootUrl,
                shouldWriteToCache = { true },
            ),
        )
        assertEquals(
            "$variantSuffix,seg1,seg2",
            multiCache.getContentMetadata(newManifest).get(MODULE_EXPECTED_SEGMENT_KEYS_METADATA_KEY, ""),
        )
        // Re-running with same inputs stays idempotent and succeeds.
        assertTrue(
            recordExpectedModuleSegmentSuffixes(
                playerCache = multiCache,
                cacheKey = root,
                expectedSuffixes = expectedSuffixes,
                mediaPlaylistBaseUri = variantUrl,
                rootStreamUrl = rootUrl,
                shouldWriteToCache = { true },
            ),
        )
    }

    @Test
    fun extractExpectedDashVodSegmentSuffixes_resolvesInitIndexAndMediaSegmentsAcrossPeriodsAndAbsoluteMultiBaseUrls() {
        val resolve: (String, String) -> String = { ref, base -> URI.create(base).resolve(ref).toString() }

        // TIDAL-style inline MPD: root BaseURL is the API playback URL while init & segments use absolute CDN URLs.
        val tidalBaseUrl = "https://api.tidal.com/v1/tracks/123/playbackinfopostpaywall"
        val initUrl = "https://sp-pr-cf.audio.tidal.com/mediatracks/abc/0.mp4?token=x"
        val seg1Url = "https://sp-pr-cf.audio.tidal.com/mediatracks/abc/1.mp4?token=x"
        val seg2Url = "https://sp-pr-cf.audio.tidal.com/mediatracks/abc/2.mp4?token=x"
        val tidalSuffixes =
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods =
                    listOf(
                        DashVodPeriodTrack(
                            baseUrls = listOf(tidalBaseUrl),
                            initRef = initUrl,
                            segmentRefs = listOf(seg1Url, seg2Url),
                        ),
                    ),
                resolveRef = resolve,
            )
        assertEquals(
            setOf(
                moduleSegmentCacheKeySuffix(initUrl),
                moduleSegmentCacheKeySuffix(seg1Url),
                moduleSegmentCacheKeySuffix(seg2Url),
            ),
            tidalSuffixes,
        )

        // Multi-period VOD + relative URLs + indexRef + redundant CDN BaseURLs when segment URIs are absolute.
        val multiPeriodSuffixes =
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods =
                    listOf(
                        DashVodPeriodTrack(
                            baseUrls = listOf("https://cdn1.example.com/p1/manifest.mpd"),
                            initRef = "init.mp4",
                            indexRef = "sidx.mp4",
                            segmentRefs = listOf("seg1.m4s", "seg2.m4s"),
                        ),
                        DashVodPeriodTrack(
                            baseUrls = listOf("https://cdn1.example.com/p2/", "https://cdn2.example.com/p2/"),
                            initRef = "https://shared.example.com/p2/init.mp4",
                            segmentRefs = listOf("https://shared.example.com/p2/seg1.m4s"),
                        ),
                    ),
                resolveRef = resolve,
            )
        assertEquals(
            setOf(
                moduleSegmentCacheKeySuffix("https://cdn1.example.com/p1/init.mp4"),
                moduleSegmentCacheKeySuffix("https://cdn1.example.com/p1/sidx.mp4"),
                moduleSegmentCacheKeySuffix("https://cdn1.example.com/p1/seg1.m4s"),
                moduleSegmentCacheKeySuffix("https://cdn1.example.com/p1/seg2.m4s"),
                moduleSegmentCacheKeySuffix("https://shared.example.com/p2/init.mp4"),
                moduleSegmentCacheKeySuffix("https://shared.example.com/p2/seg1.m4s"),
            ),
            multiPeriodSuffixes,
        )
    }

    @Test
    fun extractExpectedDashVodSegmentSuffixes_returnsEmptyForDynamicAmbiguousMultiBaseOrOverflow() {
        val resolve: (String, String) -> String = { ref, base -> URI.create(base).resolve(ref).toString() }

        assertTrue(
            extractExpectedDashVodSegmentSuffixes(
                dynamic = true,
                periods =
                    listOf(
                        DashVodPeriodTrack(
                            baseUrls = listOf("https://cdn.example.com/live/"),
                            segmentRefs = listOf("seg1.m4s"),
                        ),
                    ),
                resolveRef = resolve,
            ).isEmpty(),
        )
        assertTrue(
            extractExpectedDashVodSegmentSuffixes<String>(
                dynamic = false,
                periods = emptyList(),
                resolveRef = resolve,
            ).isEmpty(),
        )
        assertTrue(
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods = listOf(DashVodPeriodTrack(baseUrls = emptyList(), segmentRefs = listOf("seg1.m4s"))),
                resolveRef = resolve,
            ).isEmpty(),
        )
        assertTrue(
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods = listOf(DashVodPeriodTrack(baseUrls = listOf("https://cdn.example.com/"), segmentRefs = emptyList())),
                resolveRef = resolve,
            ).isEmpty(),
        )
        // Multiple CDN BaseURLs with relative refs are ambiguous -> conservatively return empty.
        assertTrue(
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods =
                    listOf(
                        DashVodPeriodTrack(
                            baseUrls = listOf("https://cdn1.example.com/audio/", "https://cdn2.example.com/audio/"),
                            segmentRefs = listOf("seg1.m4s"),
                        ),
                    ),
                resolveRef = resolve,
            ).isEmpty(),
        )
        // Segment count exceeding MAX_EXPECTED_MODULE_SEGMENTS -> rejected.
        val tooManySegments = (1..(MAX_EXPECTED_MODULE_SEGMENTS + 1)).map { "seg-$it.m4s" }
        assertTrue(
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods =
                    listOf(
                        DashVodPeriodTrack(
                            baseUrls = listOf("https://cdn.example.com/audio/"),
                            segmentRefs = tooManySegments,
                        ),
                    ),
                resolveRef = resolve,
            ).isEmpty(),
        )
    }

    @Test
    fun dashInlineManifestEndToEnd_tracksPartialToCompleteAndEvictionTransitions() {
        val resolve: (String, String) -> String = { ref, base -> URI.create(base).resolve(ref).toString() }
        val root = "module:tidal01"
        val manifestKey = "$root:manifest:inlinehash"
        val apiUrl = "https://api.tidal.com/v1/tracks/999/playbackinfopostpaywall"
        val initUrl = "https://sp-pr-cf.audio.tidal.com/mediatracks/xyz/0.mp4?token=t1"
        val seg1Url = "https://sp-pr-cf.audio.tidal.com/mediatracks/xyz/1.mp4?token=t1"
        val seg2Url = "https://sp-pr-cf.audio.tidal.com/mediatracks/xyz/2.mp4?token=t1"

        val expectedSuffixes =
            extractExpectedDashVodSegmentSuffixes(
                dynamic = false,
                periods =
                    listOf(
                        DashVodPeriodTrack(
                            baseUrls = listOf(apiUrl),
                            initRef = initUrl,
                            segmentRefs = listOf(seg1Url, seg2Url),
                        ),
                    ),
                resolveRef = resolve,
            )
        assertEquals(3, expectedSuffixes.size)

        val cache = FakeCache()
        fun FakeCache.completeSpan(key: String, bytes: Long, timestamp: Long) {
            putSpan(key, 0L, bytes, lastTouchTimestamp = timestamp)
            applyContentMetadataMutations(
                key,
                ContentMetadataMutations().apply {
                    ContentMetadataMutations.setContentLength(this, bytes)
                },
            )
        }

        val initKey = "$root:${moduleSegmentCacheKeySuffix(initUrl)}"
        val seg1Key = "$root:${moduleSegmentCacheKeySuffix(seg1Url)}"
        val seg2Key = "$root:${moduleSegmentCacheKeySuffix(seg2Url)}"

        cache.completeSpan(manifestKey, 850L, 100L)
        cache.completeSpan(initKey, 600L, 110L)
        cache.completeSpan(seg1Key, 12_000L, 120L)

        assertTrue(
            recordExpectedModuleSegmentSuffixes(
                playerCache = cache,
                cacheKey = root,
                expectedSuffixes = expectedSuffixes,
                rootStreamUrl = apiUrl,
                shouldWriteToCache = { true },
            ),
        )

        // Missing seg2 -> entire DASH family is Partial & clearable.
        val partial = inspectSongCache(cache)
        assertEquals(0L, partial.completeBytes)
        assertEquals(13_450L, partial.partialBytes)
        assertEquals(13_450L, partial.clearablePartialBytes)
        assertEquals(setOf(manifestKey, initKey, seg1Key), partial.clearablePartialKeys.toSet())
        assertTrue(isSongCacheKeyClearablePartial(cache, manifestKey))
        assertTrue(isSongCacheKeyClearablePartial(cache, seg1Key))

        // Streaming seg2 to EOF moves the whole family into completeBytes.
        cache.completeSpan(seg2Key, 10_000L, 130L)
        val complete = inspectSongCache(cache)
        assertEquals(23_450L, complete.completeBytes)
        assertEquals(0L, complete.partialBytes)
        assertTrue(complete.clearablePartialKeys.isEmpty())
        assertFalse(isSongCacheKeyClearablePartial(cache, manifestKey))
        assertFalse(isSongCacheKeyClearablePartial(cache, initKey))
        assertFalse(isSongCacheKeyClearablePartial(cache, seg2Key))

        // LRU eviction of init segment flips the remaining family back to Partial.
        cache.removeResource(initKey)
        val afterEviction = inspectSongCache(cache)
        assertEquals(0L, afterEviction.completeBytes)
        assertEquals(22_850L, afterEviction.partialBytes)
        assertEquals(setOf(manifestKey, seg1Key, seg2Key), afterEviction.clearablePartialKeys.toSet())
    }

    private fun dummyTransferListener(): TransferListener =
        Proxy.newProxyInstance(
            TransferListener::class.java.classLoader,
            arrayOf(TransferListener::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DummyTransferListener@${System.identityHashCode(proxy)}"
                else -> null
            }
        } as TransferListener

    private fun allocateDummyDataSpec(): DataSpec {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(theUnsafe, DataSpec::class.java) as DataSpec
    }
}
