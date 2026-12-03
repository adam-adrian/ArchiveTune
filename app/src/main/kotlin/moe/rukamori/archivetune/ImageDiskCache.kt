/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune

import coil3.disk.DiskCache
import coil3.request.CachePolicy
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okio.FileSystem
import okio.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock

private const val DEFAULT_MAX_IMAGE_CACHE_SIZE_MB = 512
private const val BYTES_PER_MEGABYTE = 1024L * 1024L

@Singleton
class ImageCacheInvalidationSignal
    @Inject
    constructor() {
        private val _invalidations =
            MutableSharedFlow<Unit>(
                extraBufferCapacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        val invalidations: SharedFlow<Unit> = _invalidations.asSharedFlow()

        fun notifyChanged() {
            _invalidations.tryEmit(Unit)
        }
    }

internal data class ImageDiskCacheConfig(
    val policy: CachePolicy,
    val maxSizeBytes: Long,
)

internal fun resolveImageDiskCacheConfig(maxImageCacheSizeMb: Int?): ImageDiskCacheConfig {
    val sizeMb = maxImageCacheSizeMb ?: DEFAULT_MAX_IMAGE_CACHE_SIZE_MB
    if (sizeMb == 0) return ImageDiskCacheConfig(policy = CachePolicy.DISABLED, maxSizeBytes = 0L)
    if (sizeMb < 0) return ImageDiskCacheConfig(policy = CachePolicy.ENABLED, maxSizeBytes = Long.MAX_VALUE)
    val safeSizeMb = sizeMb.toLong().coerceAtMost(Long.MAX_VALUE / BYTES_PER_MEGABYTE)
    return ImageDiskCacheConfig(policy = CachePolicy.ENABLED, maxSizeBytes = safeSizeMb * BYTES_PER_MEGABYTE)
}

internal class LazyToggleableImageDiskCache(
    override val directory: Path,
    override val fileSystem: FileSystem = FileSystem.SYSTEM,
    initialConfig: ImageDiskCacheConfig,
    trimOnFirstInit: Boolean,
    initialConfigResolved: Boolean = true,
    initialConfigGeneration: Long = 0L,
    private val createDelegate: (Long) -> DiskCache,
    private val clearUnopenedDirectory: () -> Unit = {},
    private val measureUnopenedDirectory: () -> Long = { 0L },
    private val onCacheChanged: () -> Unit = {},
) : DiskCache {
    private class DelegateHolder(
        val cache: DiskCache,
        var activeLeases: Int = 0,
        var retired: Boolean = false,
        var notifyOnShutdown: Boolean = false,
    )

    private val lock = ReentrantLock()
    private val retiringFinished = lock.newCondition()

    @Volatile private var enabled: Boolean =
        initialConfig.policy == CachePolicy.ENABLED && initialConfig.maxSizeBytes > 0L

    @Volatile private var configResolved: Boolean = initialConfigResolved

    @Volatile private var pendingMaxSizeBytes: Long = initialConfig.maxSizeBytes

    @Volatile private var isShutDown: Boolean = false

    private var trimOnFirstInit: Boolean = trimOnFirstInit
    private var didStartupTrim: Boolean = false
    private var pendingTrimOnNextInit: Boolean = false
    private var lastAppliedConfigGeneration: Long = initialConfigGeneration
    private var currentHolder: DelegateHolder? = null
    private var retiringHolder: DelegateHolder? = null
    private var shuttingDownRetiring: Boolean = false

    fun updateLimitMegabytes(maxImageCacheSizeMb: Int?) =
        updateSettings(maxImageCacheSizeMb = maxImageCacheSizeMb, trimOnFirstInit = null)

    fun updateSettings(
        maxImageCacheSizeMb: Int?,
        trimOnFirstInit: Boolean? = null,
        configGeneration: Long? = null,
    ) {
        val config = resolveImageDiskCacheConfig(maxImageCacheSizeMb)
        val toShutDown =
            lock.withLock {
                if (isShutDown) return
                if (configGeneration != null) {
                    if (configGeneration < lastAppliedConfigGeneration) return
                    lastAppliedConfigGeneration = configGeneration
                }
                configResolved = true
                if (trimOnFirstInit != null) {
                    this.trimOnFirstInit = trimOnFirstInit
                    if (trimOnFirstInit && !didStartupTrim) {
                        pendingTrimOnNextInit = true
                    }
                }
                enabled = config.policy == CachePolicy.ENABLED && config.maxSizeBytes > 0L
                val existing = currentHolder
                if (config.maxSizeBytes > 0L) {
                    if (config.maxSizeBytes < pendingMaxSizeBytes && config.maxSizeBytes < Long.MAX_VALUE) {
                        pendingTrimOnNextInit = true
                    }
                    pendingMaxSizeBytes = config.maxSizeBytes
                    val needsRecreate =
                        existing != null &&
                            (
                                existing.cache.maxSize != config.maxSizeBytes ||
                                    (pendingTrimOnNextInit && config.maxSizeBytes < Long.MAX_VALUE)
                            )
                    if (needsRecreate) {
                        retireCurrentLocked(existing, notifyOnShutdown = true)
                    } else {
                        null
                    }
                } else if (existing != null) {
                    retireCurrentLocked(existing, notifyOnShutdown = true)
                } else {
                    null
                }
            }
        if (toShutDown != null) {
            finishRetiringShutdown(toShutDown)
        }
    }

    fun trimToLimitIfNeeded(): Boolean {
        val limitBytes =
            lock.withLock {
                while (!isShutDown && (retiringHolder != null || shuttingDownRetiring)) {
                    retiringFinished.await()
                }
                if (isShutDown || !enabled || !configResolved || currentHolder != null) return false
                val limit = pendingMaxSizeBytes
                if (!pendingTrimOnNextInit || limit <= 0L || limit >= Long.MAX_VALUE) return false
                limit
            }
        if (measureUnopenedDirectory() <= limitBytes) return false
        val holder = acquireActiveLease(createIfMissing = true) ?: return false
        releaseLease(holder)
        return true
    }

    private fun retireCurrentLocked(
        existing: DelegateHolder,
        notifyOnShutdown: Boolean = false,
    ): DelegateHolder? {
        existing.retired = true
        existing.notifyOnShutdown = existing.notifyOnShutdown || notifyOnShutdown
        currentHolder = null
        retiringHolder = existing
        return if (existing.activeLeases == 0 && !shuttingDownRetiring) {
            shuttingDownRetiring = true
            existing
        } else {
            null
        }
    }

    private fun finishRetiringShutdown(holder: DelegateHolder) {
        try {
            runCatching { holder.cache.shutdown() }
        } finally {
            lock.withLock {
                if (retiringHolder === holder) {
                    retiringHolder = null
                }
                shuttingDownRetiring = false
                retiringFinished.signalAll()
            }
            if (holder.notifyOnShutdown) {
                onCacheChanged()
            }
        }
    }

    private fun releaseLease(holder: DelegateHolder) {
        val toShutDown =
            lock.withLock {
                holder.activeLeases = (holder.activeLeases - 1).coerceAtLeast(0)
                if (holder.retired && holder.activeLeases == 0 && retiringHolder === holder && !shuttingDownRetiring) {
                    shuttingDownRetiring = true
                    holder
                } else {
                    null
                }
            }
        if (toShutDown != null) {
            finishRetiringShutdown(toShutDown)
        }
    }

    private fun acquireActiveLease(createIfMissing: Boolean): DelegateHolder? {
        if (isShutDown || (createIfMissing && (!enabled || !configResolved))) return null
        var didTrim = false
        val holder =
            lock.withLock {
                if (isShutDown || (createIfMissing && (!enabled || !configResolved))) return null
                // Never open a second DiskCache in the same directory while a retired delegate is still draining/closing.
                if (retiringHolder != null) return null
                val active = currentHolder
                if (active != null && !active.retired) {
                    active.activeLeases++
                    return@withLock active
                }
                if (!createIfMissing) return null
                val limitBytes = pendingMaxSizeBytes
                if (limitBytes <= 0L) return null
                var created = createDelegate(limitBytes)
                if ((pendingTrimOnNextInit || (trimOnFirstInit && !didStartupTrim)) && limitBytes < Long.MAX_VALUE) {
                    didStartupTrim = true
                    pendingTrimOnNextInit = false
                    val initialSize = runCatching { created.size }.getOrDefault(0L)
                    if (initialSize > limitBytes) {
                        runCatching { created.shutdown() }
                        created = createDelegate(limitBytes)
                        didTrim = true
                    }
                }
                DelegateHolder(cache = created, activeLeases = 1).also { currentHolder = it }
            }
        if (didTrim) {
            onCacheChanged()
        }
        return holder
    }

    override val size: Long
        get() {
            var shutDown = false
            val leased =
                lock.withLock {
                    while (shuttingDownRetiring) {
                        retiringFinished.awaitUninterruptibly()
                    }
                    val holder = currentHolder ?: retiringHolder
                    if (holder != null) {
                        holder.activeLeases++
                        holder
                    } else {
                        shutDown = isShutDown
                        null
                    }
                }
            if (leased == null) {
                return if (shutDown) 0L else measureUnopenedDirectory()
            }
            return try {
                leased.cache.size
            } finally {
                releaseLease(leased)
            }
        }

    override val maxSize: Long
        get() =
            lock.withLock {
                if (!enabled || !configResolved) 0L else (currentHolder?.cache?.maxSize ?: pendingMaxSizeBytes)
            }

    override fun openSnapshot(key: String): DiskCache.Snapshot? {
        val holder = acquireActiveLease(createIfMissing = true) ?: return null
        val snapshot =
            try {
                holder.cache.openSnapshot(key)
            } catch (throwable: Throwable) {
                releaseLease(holder)
                throw throwable
            }
        if (snapshot == null) {
            releaseLease(holder)
            return null
        }
        return NotifyingSnapshot(holder, snapshot)
    }

    override fun openEditor(key: String): DiskCache.Editor? {
        val holder = acquireActiveLease(createIfMissing = true) ?: return null
        val editor =
            try {
                holder.cache.openEditor(key)
            } catch (throwable: Throwable) {
                releaseLease(holder)
                throw throwable
            }
        if (editor == null) {
            releaseLease(holder)
            return null
        }
        return NotifyingEditor(holder, editor)
    }

    override fun remove(key: String): Boolean {
        val holder = acquireActiveLease(createIfMissing = enabled) ?: return false
        val removed =
            try {
                holder.cache.remove(key)
            } finally {
                releaseLease(holder)
            }
        if (removed) {
            onCacheChanged()
        }
        return removed
    }

    override fun clear() {
        val leased =
            lock.withLock {
                while (shuttingDownRetiring) {
                    retiringFinished.awaitUninterruptibly()
                }
                val target = currentHolder ?: retiringHolder
                if (target != null) {
                    target.activeLeases++
                    target
                } else {
                    clearUnopenedDirectory()
                    null
                }
            }
        if (leased != null) {
            try {
                leased.cache.clear()
            } finally {
                releaseLease(leased)
            }
        }
        onCacheChanged()
    }

    override fun shutdown() {
        val toShutDown =
            lock.withLock {
                isShutDown = true
                enabled = false
                currentHolder?.let { retireCurrentLocked(it, notifyOnShutdown = false) }
            }
        if (toShutDown != null) {
            finishRetiringShutdown(toShutDown)
        }
    }

    private inner class NotifyingEditor(
        private val holder: DelegateHolder,
        private val delegate: DiskCache.Editor,
    ) : DiskCache.Editor {
        private val released = AtomicBoolean(false)

        private fun releaseOnce() {
            if (released.compareAndSet(false, true)) {
                releaseLease(holder)
            }
        }

        override val metadata: Path
            get() = delegate.metadata

        override val data: Path
            get() = delegate.data

        override fun commit() {
            try {
                delegate.commit()
            } finally {
                releaseOnce()
            }
            onCacheChanged()
        }

        override fun commitAndOpenSnapshot(): DiskCache.Snapshot? {
            val snapshot =
                try {
                    delegate.commitAndOpenSnapshot()
                } catch (throwable: Throwable) {
                    releaseOnce()
                    throw throwable
                }
            onCacheChanged()
            if (snapshot == null) {
                releaseOnce()
                return null
            }
            return if (released.compareAndSet(false, true)) {
                NotifyingSnapshot(holder, snapshot)
            } else {
                snapshot
            }
        }

        override fun abort() {
            try {
                delegate.abort()
            } finally {
                releaseOnce()
            }
        }
    }

    private inner class NotifyingSnapshot(
        private val holder: DelegateHolder,
        private val delegate: DiskCache.Snapshot,
    ) : DiskCache.Snapshot {
        private val released = AtomicBoolean(false)

        private fun releaseOnce() {
            if (released.compareAndSet(false, true)) {
                releaseLease(holder)
            }
        }

        override val metadata: Path
            get() = delegate.metadata

        override val data: Path
            get() = delegate.data

        override fun close() {
            try {
                delegate.close()
            } finally {
                releaseOnce()
            }
        }

        override fun closeAndOpenEditor(): DiskCache.Editor? {
            val editor =
                try {
                    delegate.closeAndOpenEditor()
                } catch (throwable: Throwable) {
                    releaseOnce()
                    throw throwable
                }
            if (editor == null) {
                releaseOnce()
                return null
            }
            return if (released.compareAndSet(false, true)) {
                NotifyingEditor(holder, editor)
            } else {
                editor
            }
        }
    }
}
