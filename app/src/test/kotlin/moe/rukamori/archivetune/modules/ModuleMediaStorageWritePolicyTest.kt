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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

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
