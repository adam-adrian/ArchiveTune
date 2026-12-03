/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune

import coil3.disk.DiskCache
import coil3.request.CachePolicy
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ImageDiskCacheTest {
    @Test
    fun resolveImageDiskCacheConfigMapsLimitsCorrectly() {
        val mib = 1024L * 1024L

        assertEquals(
            ImageDiskCacheConfig(policy = CachePolicy.ENABLED, maxSizeBytes = 512L * mib),
            resolveImageDiskCacheConfig(null),
        )
        assertEquals(
            ImageDiskCacheConfig(policy = CachePolicy.DISABLED, maxSizeBytes = 0L),
            resolveImageDiskCacheConfig(0),
        )
        assertEquals(
            ImageDiskCacheConfig(policy = CachePolicy.ENABLED, maxSizeBytes = Long.MAX_VALUE),
            resolveImageDiskCacheConfig(-1),
        )
        assertEquals(
            ImageDiskCacheConfig(policy = CachePolicy.ENABLED, maxSizeBytes = 256L * mib),
            resolveImageDiskCacheConfig(256),
        )
        assertEquals(
            ImageDiskCacheConfig(policy = CachePolicy.ENABLED, maxSizeBytes = Int.MAX_VALUE.toLong() * mib),
            resolveImageDiskCacheConfig(Int.MAX_VALUE),
        )
    }

    @Test
    fun startupDisabledNeverCreatesDelegateAndClearsUnopenedDirectory() {
        val cacheDir = "/virtual/coil".toPath()
        var createCalls = 0
        var unopenedClears = 0

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(0),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    createCalls++
                    FakeDiskCache(directory = cacheDir, maxSize = limit)
                },
                clearUnopenedDirectory = { unopenedClears++ },
            )

        assertEquals(0L, cache.size)
        assertEquals(0L, cache.maxSize)
        assertNull(cache.openSnapshot("cover-1"))
        assertNull(cache.openEditor("cover-1"))
        assertFalse(cache.remove("cover-1"))
        assertEquals(0, createCalls)

        cache.clear()
        assertEquals(1, unopenedClears)
        assertEquals(0, createCalls)
    }

    @Test
    fun liveToggleZeroToPositiveLazilyCreatesDelegateWithUpdatedLimit() {
        val cacheDir = "/virtual/coil".toPath()
        val createdLimits = mutableListOf<Long>()
        val delegates = mutableListOf<FakeDiskCache>()

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(0),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    createdLimits += limit
                    FakeDiskCache(directory = cacheDir, maxSize = limit).also(delegates::add)
                },
            )

        assertNull(cache.openEditor("cover-1"))
        assertEquals(0, delegates.size)

        cache.updateLimitMegabytes(512)
        assertEquals(512L * 1024L * 1024L, cache.maxSize)

        val editor = cache.openEditor("cover-1")
        assertNotNull(editor)
        editor?.commit()

        val snapshot = cache.openSnapshot("cover-1")
        assertNotNull(snapshot)
        snapshot?.close()
        assertEquals(listOf(512L * 1024L * 1024L), createdLimits)
        assertEquals(1, delegates.size)
    }

    @Test
    fun liveTogglePositiveToZeroDisablesReadsWritesRetiresDelegateAndClearsDirectoryCleanly() {
        val cacheDir = "/virtual/coil".toPath()
        val delegates = mutableListOf<FakeDiskCache>()
        var unopenedSize = 4_096L
        var unopenedClears = 0

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = unopenedSize).also(delegates::add)
                },
                clearUnopenedDirectory = {
                    unopenedClears++
                    unopenedSize = 0L
                },
                measureUnopenedDirectory = { unopenedSize },
            )

        cache.openEditor("cover-1")?.commit()
        assertEquals(1, delegates.size)
        val snapshot = cache.openSnapshot("cover-1")
        assertNotNull(snapshot)
        snapshot?.close()

        cache.updateLimitMegabytes(0)
        assertEquals(0L, cache.maxSize)
        assertEquals(1, delegates[0].shutdownCalls)
        assertNull(cache.openSnapshot("cover-1"))
        assertNull(cache.openEditor("cover-2"))

        cache.clear()
        assertEquals(1, unopenedClears)
        assertEquals(0, delegates[0].clearCalls)
        assertEquals(0L, cache.size)

        cache.updateLimitMegabytes(512)
        val editor2 = cache.openEditor("cover-2")
        assertNotNull(editor2)
        editor2?.commit()
        assertEquals(2, delegates.size)
    }

    @Test
    fun startupTrimRecreatesDelegateOnlyWhenInitialSizeExceedsFiniteLimit() {
        val cacheDir = "/virtual/coil".toPath()
        val limitBytes = 10L * 1024L * 1024L

        // initialSize > limitBytes -> shutdown first delegate once and create fresh second delegate
        val overLimitDelegates = mutableListOf<FakeDiskCache>()
        val trimmedCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(10),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    val size = if (overLimitDelegates.isEmpty()) limitBytes + 1_024L else limitBytes - 512L
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = size).also(overLimitDelegates::add)
                },
            )
        trimmedCache.openSnapshot("probe")
        assertEquals(2, overLimitDelegates.size)
        assertEquals(1, overLimitDelegates[0].shutdownCalls)
        assertEquals(0, overLimitDelegates[1].shutdownCalls)

        // initialSize <= limitBytes -> keep first delegate
        val underLimitDelegates = mutableListOf<FakeDiskCache>()
        val untrimmedUnderLimitCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(10),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = limitBytes).also(underLimitDelegates::add)
                },
            )
        untrimmedUnderLimitCache.openSnapshot("probe")
        assertEquals(1, underLimitDelegates.size)
        assertEquals(0, underLimitDelegates[0].shutdownCalls)

        // Unlimited (-1) -> skip startup trim
        val unlimitedDelegates = mutableListOf<FakeDiskCache>()
        val unlimitedCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(-1),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = limitBytes * 4L).also(unlimitedDelegates::add)
                },
            )
        unlimitedCache.openSnapshot("probe")
        assertEquals(1, unlimitedDelegates.size)
        assertEquals(0, unlimitedDelegates[0].shutdownCalls)

        // trimOnFirstInit = false -> skip startup trim even when over limit
        val disabledTrimDelegates = mutableListOf<FakeDiskCache>()
        val noTrimCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(10),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = limitBytes + 1_024L).also(disabledTrimDelegates::add)
                },
            )
        noTrimCache.openSnapshot("probe")
        assertEquals(1, disabledTrimDelegates.size)
        assertEquals(0, disabledTrimDelegates[0].shutdownCalls)
    }

    @Test
    fun shutdownClosesActiveDelegateAndBlocksSubsequentCreation() {
        val cacheDir = "/virtual/coil".toPath()
        val delegates = mutableListOf<FakeDiskCache>()

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit).also(delegates::add)
                },
            )

        cache.openEditor("cover-1")?.commit()
        assertEquals(1, delegates.size)

        cache.shutdown()
        assertEquals(1, delegates.single().shutdownCalls)

        assertNull(cache.openSnapshot("cover-1"))
        assertNull(cache.openEditor("cover-2"))
        assertEquals(0L, cache.size)
        assertFalse(cache.remove("cover-1"))
        assertEquals(1, delegates.size)
    }

    @Test
    fun notifiesOnWritesRemovalsClearsAndStartupTrimOnly() {
        val cacheDir = "/virtual/coil".toPath()
        var notifications = 0
        var unopenedClears = 0

        val disabledCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(0),
                trimOnFirstInit = false,
                createDelegate = { limit -> FakeDiskCache(directory = cacheDir, maxSize = limit) },
                clearUnopenedDirectory = { unopenedClears++ },
                onCacheChanged = { notifications++ },
            )
        disabledCache.clear()
        assertEquals(1, unopenedClears)
        assertEquals(1, notifications)

        notifications = 0
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit -> FakeDiskCache(directory = cacheDir, maxSize = limit) },
                onCacheChanged = { notifications++ },
            )

        // Editor commit notifies; abort does not
        val editor1 = cache.openEditor("cover-1")
        assertNotNull(editor1)
        editor1?.commit()
        assertEquals(1, notifications)

        val abortedEditor = cache.openEditor("cover-aborted")
        assertNotNull(abortedEditor)
        abortedEditor?.abort()
        assertEquals(1, notifications)

        // Read-only openSnapshot/close does not notify
        val readSnapshot = cache.openSnapshot("cover-1")
        assertNotNull(readSnapshot)
        readSnapshot?.close()
        assertEquals(1, notifications)

        // commitAndOpenSnapshot notifies; closing returned snapshot does not; closeAndOpenEditor -> commit notifies
        val editor2 = cache.openEditor("cover-2")
        assertNotNull(editor2)
        val committedSnapshot = editor2?.commitAndOpenSnapshot()
        assertNotNull(committedSnapshot)
        assertEquals(2, notifications)
        committedSnapshot?.close()
        assertEquals(2, notifications)

        val snapshotForEdit = cache.openSnapshot("cover-2")
        assertNotNull(snapshotForEdit)
        val reEditor = snapshotForEdit?.closeAndOpenEditor()
        assertNotNull(reEditor)
        assertEquals(2, notifications)
        reEditor?.commit()
        assertEquals(3, notifications)

        // remove notifies only when key existed
        assertFalse(cache.remove("missing-key"))
        assertEquals(3, notifications)
        assertTrue(cache.remove("cover-1"))
        assertEquals(4, notifications)

        // clear notifies when delegate is active
        cache.clear()
        assertEquals(5, notifications)
    }

    @Test
    fun startupTrimNotifiesOnlyWhenTrimActuallyRuns() {
        val cacheDir = "/virtual/coil".toPath()
        val limitBytes = 10L * 1024L * 1024L

        // initialSize > limitBytes -> notifies once for startup trim
        var overLimitNotifications = 0
        val overLimitDelegates = mutableListOf<FakeDiskCache>()
        val trimmedCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(10),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    val size = if (overLimitDelegates.isEmpty()) limitBytes + 1_024L else limitBytes - 512L
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = size).also(overLimitDelegates::add)
                },
                onCacheChanged = { overLimitNotifications++ },
            )
        trimmedCache.openSnapshot("probe")
        assertEquals(1, overLimitNotifications)

        // initialSize <= limitBytes -> does not notify
        var underLimitNotifications = 0
        val underLimitCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(10),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = limitBytes)
                },
                onCacheChanged = { underLimitNotifications++ },
            )
        underLimitCache.openSnapshot("probe")
        assertEquals(0, underLimitNotifications)

        // Unlimited (-1) -> does not notify
        var unlimitedNotifications = 0
        val unlimitedCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(-1),
                trimOnFirstInit = true,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = limitBytes * 4L)
                },
                onCacheChanged = { unlimitedNotifications++ },
            )
        unlimitedCache.openSnapshot("probe")
        assertEquals(0, unlimitedNotifications)

        // trimOnFirstInit = false -> does not notify
        var noTrimNotifications = 0
        val noTrimCache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(10),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = limitBytes + 1_024L)
                },
                onCacheChanged = { noTrimNotifications++ },
            )
        noTrimCache.openSnapshot("probe")
        assertEquals(0, noTrimNotifications)
    }

    @Test
    fun liveNonZeroLimitChangesRecreateDelegateWithNewMaxSize() {
        val cacheDir = "/virtual/coil".toPath()
        val delegates = mutableListOf<FakeDiskCache>()
        var notifications = 0
        val mib = 1024L * 1024L

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit).also(delegates::add)
                },
                onCacheChanged = { notifications++ },
            )

        cache.openEditor("cover-1")?.commit()
        assertEquals(1, delegates.size)
        assertEquals(512L * mib, cache.maxSize)

        // Same limit does not recreate
        cache.updateLimitMegabytes(512)
        assertEquals(1, delegates.size)
        assertEquals(0, delegates[0].shutdownCalls)

        // 512 -> 128 shuts down active delegate and lazily creates 128 MB delegate on next use
        notifications = 0
        cache.updateLimitMegabytes(128)
        assertEquals(1, delegates[0].shutdownCalls)
        assertEquals(1, notifications)
        assertEquals(128L * mib, cache.maxSize)
        cache.openEditor("cover-2")?.commit()
        assertEquals(2, delegates.size)
        assertEquals(128L * mib, delegates[1].maxSize)

        // 128 -> Unlimited (-1) shuts down and recreates with Long.MAX_VALUE
        cache.updateLimitMegabytes(-1)
        assertEquals(1, delegates[1].shutdownCalls)
        assertEquals(Long.MAX_VALUE, cache.maxSize)
        cache.openEditor("cover-3")?.commit()
        assertEquals(3, delegates.size)
        assertEquals(Long.MAX_VALUE, delegates[2].maxSize)

        // Unlimited -> 0 retires active delegate cleanly; re-enabling 128 MB lazily opens a fresh delegate
        cache.updateLimitMegabytes(0)
        assertEquals(0L, cache.maxSize)
        assertEquals(1, delegates[2].shutdownCalls)
        cache.updateLimitMegabytes(128)
        assertEquals(1, delegates[2].shutdownCalls)
        assertEquals(128L * mib, cache.maxSize)
        cache.openEditor("cover-4")?.commit()
        assertEquals(4, delegates.size)
        assertEquals(128L * mib, delegates[3].maxSize)
    }

    @Test
    fun liveLimitChangeDefersShutdownUntilActiveEditorAndSnapshotFinish() {
        val cacheDir = "/virtual/coil".toPath()
        val delegates = mutableListOf<FakeDiskCache>()
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit).also(delegates::add)
                },
            )

        val editor = cache.openEditor("cover-1")
        assertNotNull(editor)
        assertEquals(1, delegates.size)

        cache.updateLimitMegabytes(128)
        assertEquals(0, delegates[0].shutdownCalls)

        // While retired delegate is still leased, new callers get null instead of opening a concurrent delegate
        assertNull(cache.openSnapshot("cover-2"))
        assertNull(cache.openEditor("cover-2"))
        assertEquals(1, delegates.size)

        // Active editor still commits cleanly and transfers lease to returned snapshot
        val snapshot = editor!!.commitAndOpenSnapshot()
        assertNotNull(snapshot)
        assertEquals(0, delegates[0].shutdownCalls)

        // Only after final snapshot closes does retired delegate shut down
        snapshot!!.close()
        assertEquals(1, delegates[0].shutdownCalls)

        // Next access lazily creates fresh 128 MB delegate
        cache.openEditor("cover-3")?.commit()
        assertEquals(2, delegates.size)
        assertEquals(128L * 1024L * 1024L, delegates[1].maxSize)
    }

    @Test
    fun liveLimitReductionTrimsOnNextOpenWhenExistingSizeExceedsNewLimit() {
        val cacheDir = "/virtual/coil".toPath()
        val mib = 1024L * 1024L
        val delegates = mutableListOf<FakeDiskCache>()
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    val initialSize = if (delegates.size <= 1) 25L * mib else 8L * mib
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = initialSize).also(delegates::add)
                },
            )

        cache.openEditor("cover-1")?.commit()
        assertEquals(1, delegates.size)

        cache.updateLimitMegabytes(10)
        assertEquals(1, delegates[0].shutdownCalls)

        cache.openSnapshot("cover-1")
        assertEquals(3, delegates.size)
        assertEquals(1, delegates[1].shutdownCalls)
        assertEquals(0, delegates[2].shutdownCalls)
        assertEquals(10L * mib, delegates[2].maxSize)
    }

    @Test
    fun concurrentClearAndLimitChangeDoNotCloseDelegateUnderActiveClear() {
        val cacheDir = "/virtual/coil".toPath()
        val enteredClear = CountDownLatch(1)
        val allowClearFinish = CountDownLatch(1)
        val shutdownCompleted = AtomicInteger(0)
        val secondCreateSawCompletedShutdown = AtomicInteger(-1)
        val delegates = mutableListOf<FakeDiskCache>()

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    if (delegates.isNotEmpty()) {
                        secondCreateSawCompletedShutdown.set(shutdownCompleted.get())
                    }
                    FakeDiskCache(
                        directory = cacheDir,
                        maxSize = limit,
                        onClear = {
                            enteredClear.countDown()
                            assertTrue(allowClearFinish.await(5, TimeUnit.SECONDS))
                        },
                        onShutdown = {
                            shutdownCompleted.set(1)
                        },
                    ).also(delegates::add)
                },
            )

        cache.openEditor("cover-1")?.commit()
        assertEquals(1, delegates.size)

        val clearError = AtomicReference<Throwable?>()
        val clearThread =
            Thread {
                try {
                    cache.clear()
                } catch (throwable: Throwable) {
                    clearError.set(throwable)
                }
            }
        clearThread.start()
        assertTrue(enteredClear.await(5, TimeUnit.SECONDS))

        // Retiring while clear() is in flight must not shut down delegate or allow a second instance yet
        cache.updateLimitMegabytes(128)
        assertEquals(0, delegates[0].shutdownCalls)
        assertNull(cache.openEditor("cover-2"))
        assertEquals(1, delegates.size)

        allowClearFinish.countDown()
        clearThread.join(5_000)
        assertNull(clearError.get())
        assertEquals(1, delegates[0].clearCalls)
        assertEquals(1, delegates[0].shutdownCalls)
        assertEquals(1, shutdownCompleted.get())

        cache.openEditor("cover-3")?.commit()
        assertEquals(2, delegates.size)
        assertEquals(1, secondCreateSawCompletedShutdown.get())
    }

    @Test
    fun coldStartSmartTrimmerUpdateEnablesTrimBeforeFirstOpen() {
        val cacheDir = "/virtual/coil".toPath()
        val limitBytes = 10L * 1024L * 1024L
        val delegates = mutableListOf<FakeDiskCache>()

        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(null),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    val size = if (delegates.isEmpty()) limitBytes + 1_024L else limitBytes - 512L
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = size).also(delegates::add)
                },
            )

        cache.updateSettings(maxImageCacheSizeMb = 10, trimOnFirstInit = true)
        cache.openSnapshot("probe")
        assertEquals(2, delegates.size)
        assertEquals(1, delegates[0].shutdownCalls)
        assertEquals(0, delegates[1].shutdownCalls)
    }

    @Test
    fun sizeDoesNotOpenDelegateAfterClearAndReflectsUnopenedFilesWhenDisabled() {
        val cacheDir = "/virtual/coil".toPath()
        var createCalls = 0
        var unopenedSize = 4_096L
        var unopenedClears = 0

        val disabledWithLeftover =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(0),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    createCalls++
                    FakeDiskCache(directory = cacheDir, maxSize = limit)
                },
                clearUnopenedDirectory = {
                    unopenedClears++
                    unopenedSize = 0L
                },
                measureUnopenedDirectory = { unopenedSize },
            )
        assertEquals(4_096L, disabledWithLeftover.size)
        assertEquals(0, createCalls)
        disabledWithLeftover.clear()
        assertEquals(1, unopenedClears)
        assertEquals(0L, disabledWithLeftover.size)
        assertEquals(0, createCalls)

        val enabledUnopened =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    createCalls++
                    FakeDiskCache(directory = cacheDir, maxSize = limit)
                },
                clearUnopenedDirectory = { unopenedSize = 0L },
                measureUnopenedDirectory = { unopenedSize },
            )
        enabledUnopened.clear()
        assertEquals(0L, enabledUnopened.size)
        assertEquals(0, createCalls)
    }

    @Test
    fun unresolvedInitialConfigSkipsOpeningDelegateUntilSettingsConfirm() {
        val cacheDir = "/virtual/coil".toPath()
        var createCalls = 0
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(null),
                trimOnFirstInit = false,
                initialConfigResolved = false,
                initialConfigGeneration = 0L,
                createDelegate = { limit ->
                    createCalls++
                    FakeDiskCache(directory = cacheDir, maxSize = limit)
                },
            )

        assertEquals(0L, cache.maxSize)
        assertNull(cache.openEditor("cover-cold-start"))
        assertNull(cache.openSnapshot("cover-cold-start"))
        assertEquals(0, createCalls)

        cache.updateSettings(maxImageCacheSizeMb = 0, trimOnFirstInit = false, configGeneration = 1L)
        assertNull(cache.openEditor("cover-disabled"))
        assertEquals(0, createCalls)

        cache.updateSettings(maxImageCacheSizeMb = 64, trimOnFirstInit = false, configGeneration = 2L)
        val editor = cache.openEditor("cover-enabled")
        assertNotNull(editor)
        editor?.commit()
        assertEquals(1, createCalls)
    }

    @Test
    fun staleConfigGenerationDoesNotOverwriteNewerSettings() {
        val cacheDir = "/virtual/coil".toPath()
        val mib = 1024L * 1024L
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                initialConfigResolved = true,
                initialConfigGeneration = 1L,
                createDelegate = { limit -> FakeDiskCache(directory = cacheDir, maxSize = limit) },
            )

        cache.updateSettings(maxImageCacheSizeMb = 128, trimOnFirstInit = false, configGeneration = 2L)
        assertEquals(128L * mib, cache.maxSize)

        cache.updateSettings(maxImageCacheSizeMb = 512, trimOnFirstInit = false, configGeneration = 1L)
        assertEquals(128L * mib, cache.maxSize)
    }

    @Test
    fun deferredRetireNotifiesOnCacheChangedOnlyAfterLastLeaseCloses() {
        val cacheDir = "/virtual/coil".toPath()
        var notifications = 0
        val delegates = mutableListOf<FakeDiskCache>()
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    FakeDiskCache(directory = cacheDir, maxSize = limit).also(delegates::add)
                },
                onCacheChanged = { notifications++ },
            )

        cache.openEditor("cover-1")?.commit()
        notifications = 0

        val snapshot = cache.openSnapshot("cover-1")
        assertNotNull(snapshot)
        assertEquals(0, notifications)

        cache.updateLimitMegabytes(128)
        assertEquals(0, delegates[0].shutdownCalls)
        assertEquals(0, notifications)

        snapshot!!.close()
        assertEquals(1, delegates[0].shutdownCalls)
        assertEquals(1, notifications)
    }

    @Test
    fun trimToLimitIfNeededTrimsOversizedDirectoryAndStaysLazyWhenWithinLimit() {
        val cacheDir = "/virtual/coil".toPath()
        val mib = 1024L * 1024L
        var unopenedSize = 5L * mib
        val delegates = mutableListOf<FakeDiskCache>()
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(512),
                trimOnFirstInit = false,
                createDelegate = { limit ->
                    val size = if (delegates.isEmpty()) 25L * mib else 8L * mib
                    FakeDiskCache(directory = cacheDir, maxSize = limit, initialSize = size).also(delegates::add)
                },
                measureUnopenedDirectory = { unopenedSize },
            )

        cache.updateSettings(maxImageCacheSizeMb = 10, trimOnFirstInit = false)
        assertFalse(cache.trimToLimitIfNeeded())
        assertEquals(0, delegates.size)

        unopenedSize = 25L * mib
        assertTrue(cache.trimToLimitIfNeeded())
        assertEquals(2, delegates.size)
        assertEquals(1, delegates[0].shutdownCalls)
        assertEquals(10L * mib, delegates[1].maxSize)
    }

    @Test
    fun sizeMeasuresUnopenedDirectoryWithoutHoldingLock() {
        val cacheDir = "/virtual/coil".toPath()
        val mib = 1024L * 1024L
        val enteredMeasure = CountDownLatch(1)
        val releaseMeasure = CountDownLatch(1)
        val cache =
            LazyToggleableImageDiskCache(
                directory = cacheDir,
                initialConfig = resolveImageDiskCacheConfig(128),
                trimOnFirstInit = false,
                createDelegate = { limit -> FakeDiskCache(directory = cacheDir, maxSize = limit) },
                measureUnopenedDirectory = {
                    enteredMeasure.countDown()
                    assertTrue(releaseMeasure.await(5, TimeUnit.SECONDS))
                    42L
                },
            )

        val measuredRef = AtomicReference<Long?>()
        val measureThread = Thread { measuredRef.set(cache.size) }
        measureThread.start()
        assertTrue(enteredMeasure.await(5, TimeUnit.SECONDS))

        val maxSizeRef = AtomicReference<Long?>()
        val readerThread = Thread { maxSizeRef.set(cache.maxSize) }
        readerThread.start()
        readerThread.join(2_000)
        assertFalse("maxSize should not block while unopened directory is being measured", readerThread.isAlive)
        assertEquals(128L * mib, maxSizeRef.get())

        releaseMeasure.countDown()
        measureThread.join(5_000)
        assertEquals(42L, measuredRef.get())
    }

    private class FakeDiskCache(
        override val directory: Path,
        override val maxSize: Long,
        initialSize: Long = 0L,
        private val onClear: () -> Unit = {},
        private val onShutdown: () -> Unit = {},
    ) : DiskCache {
        override val fileSystem: FileSystem = FileSystem.SYSTEM
        private val entries = linkedSetOf<String>()
        private var currentSize: Long = initialSize
        @Volatile private var closed = false
        var clearCalls: Int = 0
            private set
        var shutdownCalls: Int = 0
            private set

        private fun checkNotClosed() {
            check(!closed) { "cache is closed" }
        }

        override val size: Long
            get() {
                checkNotClosed()
                return currentSize
            }

        override fun openSnapshot(key: String): DiskCache.Snapshot? {
            checkNotClosed()
            return if (key in entries) FakeSnapshot(key) else null
        }

        override fun openEditor(key: String): DiskCache.Editor? {
            checkNotClosed()
            return FakeEditor(key)
        }

        override fun remove(key: String): Boolean {
            checkNotClosed()
            val removed = entries.remove(key)
            if (removed && entries.isEmpty()) {
                currentSize = 0L
            }
            return removed
        }

        override fun clear() {
            checkNotClosed()
            onClear()
            clearCalls++
            entries.clear()
            currentSize = 0L
        }

        override fun shutdown() {
            closed = true
            shutdownCalls++
            onShutdown()
        }

        private inner class FakeSnapshot(
            private val key: String,
        ) : DiskCache.Snapshot {
            override val metadata: Path = "$directory/$key.meta".toPath()
            override val data: Path = "$directory/$key.data".toPath()

            override fun close() {
                checkNotClosed()
            }

            override fun closeAndOpenEditor(): DiskCache.Editor {
                checkNotClosed()
                return FakeEditor(key)
            }
        }

        private inner class FakeEditor(
            private val key: String,
        ) : DiskCache.Editor {
            override val metadata: Path = "$directory/$key.meta".toPath()
            override val data: Path = "$directory/$key.data".toPath()

            override fun commit() {
                checkNotClosed()
                entries += key
                if (currentSize == 0L) {
                    currentSize = 1_024L
                }
            }

            override fun commitAndOpenSnapshot(): DiskCache.Snapshot {
                commit()
                return FakeSnapshot(key)
            }

            override fun abort() {
                checkNotClosed()
            }
        }
    }
}
