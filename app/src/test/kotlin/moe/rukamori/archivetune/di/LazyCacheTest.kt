/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.di

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import moe.rukamori.archivetune.cache.FakeCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(UnstableApi::class)
class LazyCacheTest {
    @Test
    fun concurrentBlockingStartReadWriteAndReleaseHoleSpanDoesNotDeadlock() {
        val enteredBlockingCall = CountDownLatch(1)
        val holeReleased = CountDownLatch(1)
        val returnedSpan = CacheSpan("song-1", 0L, 1024L)
        val holeSpan = CacheSpan("song-1", 0L, 1024L)

        val delegate =
            object : FakeCache() {
                override fun startReadWrite(
                    key: String,
                    position: Long,
                    length: Long,
                ): CacheSpan {
                    enteredBlockingCall.countDown()
                    assertTrue(
                        "Timed out waiting for releaseHoleSpan while startReadWrite blocked",
                        holeReleased.await(5, TimeUnit.SECONDS),
                    )
                    return returnedSpan
                }

                override fun releaseHoleSpan(holeSpan: CacheSpan) {
                    holeReleased.countDown()
                }
            }

        val lazyCache = LazyCache { delegate }
        val resultRef = AtomicReference<CacheSpan?>()
        val errorRef = AtomicReference<Throwable?>()

        val readerThread =
            Thread {
                try {
                    resultRef.set(lazyCache.startReadWrite("song-1", 0L, 1024L))
                } catch (throwable: Throwable) {
                    errorRef.set(throwable)
                }
            }
        readerThread.start()

        assertTrue(
            "Timed out waiting for worker thread to enter startReadWrite",
            enteredBlockingCall.await(5, TimeUnit.SECONDS),
        )
        lazyCache.releaseHoleSpan(holeSpan)

        readerThread.join(5_000)
        assertTrue("Worker thread did not finish in time", !readerThread.isAlive)
        assertNull(errorRef.get())
        assertSame(returnedSpan, resultRef.get())
    }

    @Test
    fun initializesLazilyAndOnlyOnceAcrossConcurrentCalls() {
        val createCount = AtomicInteger(0)
        val delegate = FakeCache().apply { putSpan("song-1", 0L, 512L) }
        val lazyCache =
            LazyCache {
                createCount.incrementAndGet()
                delegate
            }

        lazyCache.release()
        assertEquals(0, createCount.get())

        val threadCount = 8
        val startGate = CountDownLatch(1)
        val finishedGate = CountDownLatch(threadCount)
        val errors = AtomicReference<Throwable?>()

        val threads =
            List(threadCount) { index ->
                Thread {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        if (index % 2 == 0) {
                            assertEquals(512L, lazyCache.cacheSpace)
                        } else {
                            assertEquals(setOf("song-1"), lazyCache.keys)
                        }
                    } catch (throwable: Throwable) {
                        errors.compareAndSet(null, throwable)
                    } finally {
                        finishedGate.countDown()
                    }
                }
            }

        threads.forEach(Thread::start)
        startGate.countDown()

        assertTrue(finishedGate.await(5, TimeUnit.SECONDS))
        threads.forEach { it.join(5_000) }
        assertNull(errors.get())
        assertEquals(1, createCount.get())
    }

    @Test
    fun releaseClearsDelegateAndInvokesReleaseOutsideLock() {
        val enteredRelease = CountDownLatch(1)
        val allowReleaseReturn = CountDownLatch(1)
        val releaseCompleted = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)

        val delegate =
            object : FakeCache() {
                override fun release() {
                    releaseCalls.incrementAndGet()
                    enteredRelease.countDown()
                    assertTrue(allowReleaseReturn.await(5, TimeUnit.SECONDS))
                    releaseCompleted.set(1)
                }
            }

        val lazyCache = LazyCache { delegate }
        lazyCache.keys

        val firstReleaseError = AtomicReference<Throwable?>()
        val firstReleaseThread =
            Thread {
                try {
                    lazyCache.release()
                } catch (throwable: Throwable) {
                    firstReleaseError.set(throwable)
                }
            }
        firstReleaseThread.start()

        assertTrue(enteredRelease.await(5, TimeUnit.SECONDS))

        // Concurrent second release waits until first delegate.release() completes so folder unlock has finished
        val secondReleaseSawCompleted = AtomicInteger(-1)
        val secondReleaseFinished = CountDownLatch(1)
        val secondReleaseError = AtomicReference<Throwable?>()
        val secondReleaseThread =
            Thread {
                try {
                    lazyCache.release()
                    secondReleaseSawCompleted.set(releaseCompleted.get())
                } catch (throwable: Throwable) {
                    secondReleaseError.set(throwable)
                } finally {
                    secondReleaseFinished.countDown()
                }
            }
        secondReleaseThread.start()

        assertFalse(secondReleaseFinished.await(50, TimeUnit.MILLISECONDS))

        allowReleaseReturn.countDown()
        firstReleaseThread.join(5_000)
        secondReleaseThread.join(5_000)
        assertTrue(!firstReleaseThread.isAlive)
        assertTrue(!secondReleaseThread.isAlive)
        assertNull(firstReleaseError.get())
        assertNull(secondReleaseError.get())
        assertEquals(1, secondReleaseSawCompleted.get())
        assertEquals(1, releaseCalls.get())
    }

    @Test
    fun delegateWaitsForInProgressReleaseBeforeCreatingNewInstance() {
        val enteredRelease = CountDownLatch(1)
        val allowReleaseReturn = CountDownLatch(1)
        val releaseCompleted = AtomicInteger(0)
        val createCount = AtomicInteger(0)
        val secondInitSawCompletedRelease = AtomicInteger(-1)

        val firstDelegate =
            object : FakeCache() {
                override fun release() {
                    enteredRelease.countDown()
                    assertTrue(allowReleaseReturn.await(5, TimeUnit.SECONDS))
                    releaseCompleted.set(1)
                }
            }
        val secondDelegate = FakeCache().apply { putSpan("song-2", 0L, 256L) }

        val lazyCache =
            LazyCache {
                val count = createCount.incrementAndGet()
                if (count == 1) {
                    firstDelegate
                } else {
                    secondInitSawCompletedRelease.set(releaseCompleted.get())
                    secondDelegate
                }
            }

        lazyCache.keys
        assertEquals(1, createCount.get())

        val releaseError = AtomicReference<Throwable?>()
        val releaseThread =
            Thread {
                try {
                    lazyCache.release()
                } catch (throwable: Throwable) {
                    releaseError.set(throwable)
                }
            }
        releaseThread.start()
        assertTrue(enteredRelease.await(5, TimeUnit.SECONDS))

        val callerKeys = AtomicReference<Set<String>?>()
        val callerError = AtomicReference<Throwable?>()
        val callerThread =
            Thread {
                try {
                    callerKeys.set(lazyCache.keys)
                } catch (throwable: Throwable) {
                    callerError.set(throwable)
                }
            }
        callerThread.start()

        Thread.sleep(50)
        assertEquals(1, createCount.get())

        allowReleaseReturn.countDown()
        releaseThread.join(5_000)
        callerThread.join(5_000)

        assertTrue(!releaseThread.isAlive)
        assertTrue(!callerThread.isAlive)
        assertNull(releaseError.get())
        assertNull(callerError.get())
        assertEquals(2, createCount.get())
        assertEquals(1, secondInitSawCompletedRelease.get())
        assertEquals(setOf("song-2"), callerKeys.get())
    }

    @Test
    fun releaseWaitsForInFlightOperationBeforeCallingDelegateRelease() {
        val enteredKeys = CountDownLatch(1)
        val allowKeysReturn = CountDownLatch(1)
        val releaseWhileInFlight = AtomicInteger(0)
        val inFlightFinished = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)

        val delegate =
            object : FakeCache() {
                override fun getKeys(): java.util.NavigableSet<String> {
                    enteredKeys.countDown()
                    assertTrue(allowKeysReturn.await(5, TimeUnit.SECONDS))
                    inFlightFinished.set(1)
                    return super.getKeys()
                }

                override fun release() {
                    if (inFlightFinished.get() == 0) {
                        releaseWhileInFlight.incrementAndGet()
                    }
                    releaseCalls.incrementAndGet()
                }
            }

        val lazyCache = LazyCache { delegate }
        val keysThread = Thread { lazyCache.keys }
        keysThread.start()
        assertTrue(enteredKeys.await(5, TimeUnit.SECONDS))

        val releaseFinished = CountDownLatch(1)
        val releaseThread =
            Thread {
                lazyCache.release()
                releaseFinished.countDown()
            }
        releaseThread.start()

        assertFalse(releaseFinished.await(50, TimeUnit.MILLISECONDS))
        assertEquals(0, releaseCalls.get())

        allowKeysReturn.countDown()
        keysThread.join(5_000)
        releaseThread.join(5_000)

        assertTrue(releaseFinished.await(5, TimeUnit.SECONDS))
        assertEquals(1, releaseCalls.get())
        assertEquals(0, releaseWhileInFlight.get())
    }

    @Test
    fun releaseWhileStartReadWriteBlockedAllowsReleaseHoleSpanToUnblockAndDrain() {
        val enteredStartReadWrite = CountDownLatch(1)
        val holeReleased = CountDownLatch(1)
        val releaseCalls = AtomicInteger(0)
        val holeSpan = CacheSpan("song-1", 0L, 1024L)
        val returnedSpan = CacheSpan("song-1", 0L, 1024L)

        val delegate =
            object : FakeCache() {
                override fun startReadWrite(
                    key: String,
                    position: Long,
                    length: Long,
                ): CacheSpan {
                    enteredStartReadWrite.countDown()
                    assertTrue(holeReleased.await(5, TimeUnit.SECONDS))
                    return returnedSpan
                }

                override fun releaseHoleSpan(holeSpan: CacheSpan) {
                    holeReleased.countDown()
                }

                override fun release() {
                    releaseCalls.incrementAndGet()
                }
            }

        val lazyCache = LazyCache { delegate }
        val readerThread = Thread { lazyCache.startReadWrite("song-1", 0L, 1024L) }
        readerThread.start()
        assertTrue(enteredStartReadWrite.await(5, TimeUnit.SECONDS))

        val releaseFinished = CountDownLatch(1)
        val releaseThread =
            Thread {
                lazyCache.release()
                releaseFinished.countDown()
            }
        releaseThread.start()

        assertFalse(releaseFinished.await(50, TimeUnit.MILLISECONDS))
        lazyCache.releaseHoleSpan(holeSpan)

        readerThread.join(5_000)
        releaseThread.join(5_000)
        assertEquals(1, releaseCalls.get())
    }

    @Test
    fun cacheSpaceIfInitializedAndMightHaveCachedDataDoNotWakeUninitializedDelegate() {
        val tempDir = Files.createTempDirectory("lazy-cache-test").toFile()
        try {
            val createCount = AtomicInteger(0)
            val delegate = FakeCache().apply { putSpan("song-1", 0L, 128L) }
            val lazyCache =
                LazyCache {
                    createCount.incrementAndGet()
                    delegate
                }

            assertFalse(lazyCache.isInitialized)
            assertNull(lazyCache.cacheSpaceIfInitialized())
            assertFalse(lazyCache.mightHaveCachedData(tempDir))
            assertEquals(0, createCount.get())

            // Non-empty file triggers conservative true without opening SimpleCache
            File(tempDir, "0.v3.exo").writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(lazyCache.mightHaveCachedData(tempDir))
            assertEquals(0, createCount.get())

            // Once opened, reads cached space without extra creation
            assertEquals(128L, lazyCache.cacheSpace)
            assertTrue(lazyCache.isInitialized)
            assertEquals(128L, lazyCache.cacheSpaceIfInitialized())
            assertEquals(1, createCount.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun releaseForMigrationBlocksReopenUntilResumed() {
        val createCount = AtomicInteger(0)
        val lazyCache =
            LazyCache {
                createCount.incrementAndGet()
                FakeCache().apply { putSpan("song-1", 0L, 64L) }
            }

        assertEquals(64L, lazyCache.cacheSpace)
        assertEquals(1, createCount.get())

        lazyCache.releaseForMigration()
        assertNull(lazyCache.cacheSpaceIfInitialized())
        assertEquals(1, createCount.get())

        var thrown: Throwable? = null
        try {
            lazyCache.getCachedSpans("song-1")
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is Cache.CacheException)
        assertEquals(1, createCount.get())

        lazyCache.resumeAfterMigration()
        assertEquals(64L, lazyCache.cacheSpace)
        assertEquals(2, createCount.get())
    }
}
