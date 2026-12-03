/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.di

import android.content.Context
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import moe.rukamori.archivetune.constants.MaxSongCacheSizeKey
import moe.rukamori.archivetune.db.InternalDatabase
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.storage.StorageFolderKind
import moe.rukamori.archivetune.storage.StorageLocationRepository
import moe.rukamori.archivetune.utils.dataStore
import moe.rukamori.archivetune.utils.get
import java.io.File
import java.util.NavigableSet
import java.util.TreeSet
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlin.concurrent.withLock

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class PlayerCache

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DownloadCache

@Singleton
class CacheInvalidationSignal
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

internal class NotifyingCacheEvictor(
    private val delegate: CacheEvictor,
    private val onCacheChanged: () -> Unit,
) : CacheEvictor {
    override fun requiresCacheSpanTouches(): Boolean = delegate.requiresCacheSpanTouches()

    override fun onCacheInitialized() {
        delegate.onCacheInitialized()
        onCacheChanged()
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
        onCacheChanged()
    }

    override fun onSpanRemoved(
        cache: Cache,
        span: CacheSpan,
    ) {
        delegate.onSpanRemoved(cache, span)
        onCacheChanged()
    }

    override fun onSpanTouched(
        cache: Cache,
        oldSpan: CacheSpan,
        newSpan: CacheSpan,
    ) {
        delegate.onSpanTouched(cache, oldSpan, newSpan)
    }
}

internal class LazyCache<T : Cache>(
    private val create: () -> T,
) : Cache {
    private class CacheHolder<T : Cache>(
        val cache: T,
        var activeCalls: Int = 0,
        var retired: Boolean = false,
    )

    private val lock = ReentrantLock()
    private val releaseFinished = lock.newCondition()
    private var currentHolder: CacheHolder<T>? = null
    private var retiringHolder: CacheHolder<T>? = null
    private var releasing = false
    private var migrationSuspended = false

    val isInitialized: Boolean
        get() = lock.withLock { currentHolder != null }

    fun cacheSpaceIfInitialized(): Long? {
        val holder =
            lock.withLock {
                if (migrationSuspended) return null
                val existing = currentHolder
                if (existing == null || existing.retired) return null
                existing.activeCalls++
                existing
            }
        return try {
            holder.cache.cacheSpace
        } finally {
            releaseCall(holder)
        }
    }

    private fun acquireHolder(allowDrainingRetiring: Boolean): CacheHolder<T> =
        lock.withLock {
            if (allowDrainingRetiring) {
                val active = currentHolder
                if (active != null && !active.retired) {
                    active.activeCalls++
                    return@withLock active
                }
                val retiring = retiringHolder
                if (retiring != null && !releasing) {
                    retiring.activeCalls++
                    return@withLock retiring
                }
            }
            while (releasing || retiringHolder != null) {
                releaseFinished.awaitUninterruptibly()
            }
            if (migrationSuspended) {
                throw Cache.CacheException("Cache is temporarily unavailable during storage migration")
            }
            val existing = currentHolder
            if (existing != null && !existing.retired) {
                existing.activeCalls++
                return@withLock existing
            }
            val created = CacheHolder(cache = create(), activeCalls = 1)
            currentHolder = created
            created
        }

    private fun releaseCall(holder: CacheHolder<T>) {
        lock.withLock {
            holder.activeCalls = (holder.activeCalls - 1).coerceAtLeast(0)
            if (holder.retired && holder.activeCalls == 0) {
                releaseFinished.signalAll()
            }
        }
    }

    private inline fun <R> withActiveDelegate(
        allowDrainingRetiring: Boolean = false,
        block: (T) -> R,
    ): R {
        val holder = acquireHolder(allowDrainingRetiring)
        return try {
            block(holder.cache)
        } finally {
            releaseCall(holder)
        }
    }

    override fun addListener(
        key: String,
        listener: Cache.Listener,
    ) = withActiveDelegate { it.addListener(key, listener) }

    override fun removeListener(
        key: String,
        listener: Cache.Listener,
    ) = withActiveDelegate { it.removeListener(key, listener) }

    override fun getCachedSpans(key: String): NavigableSet<CacheSpan> = withActiveDelegate { it.getCachedSpans(key) }

    override fun getKeys(): NavigableSet<String> = withActiveDelegate { TreeSet(it.keys) }

    override fun getCacheSpace(): Long = withActiveDelegate { it.cacheSpace }

    override fun getUid(): Long = withActiveDelegate { it.uid }

    override fun getCachedLength(
        key: String,
        position: Long,
        length: Long,
    ): Long = withActiveDelegate { it.getCachedLength(key, position, length) }

    override fun getCachedBytes(
        key: String,
        position: Long,
        length: Long,
    ): Long = withActiveDelegate { it.getCachedBytes(key, position, length) }

    override fun applyContentMetadataMutations(
        key: String,
        mutations: ContentMetadataMutations,
    ) = withActiveDelegate { it.applyContentMetadataMutations(key, mutations) }

    override fun getContentMetadata(key: String): ContentMetadata = withActiveDelegate { it.getContentMetadata(key) }

    override fun startReadWrite(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan = withActiveDelegate { it.startReadWrite(key, position, length) }

    override fun startReadWriteNonBlocking(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? = withActiveDelegate { it.startReadWriteNonBlocking(key, position, length) }

    override fun startFile(
        key: String,
        position: Long,
        maxLength: Long,
    ): File = withActiveDelegate { it.startFile(key, position, maxLength) }

    override fun commitFile(
        file: File,
        length: Long,
    ) = withActiveDelegate(allowDrainingRetiring = true) { it.commitFile(file, length) }

    override fun releaseHoleSpan(holeSpan: CacheSpan) =
        withActiveDelegate(allowDrainingRetiring = true) { it.releaseHoleSpan(holeSpan) }

    override fun removeSpan(span: CacheSpan) =
        withActiveDelegate(allowDrainingRetiring = true) { it.removeSpan(span) }

    override fun removeResource(key: String) = withActiveDelegate { it.removeResource(key) }

    override fun isCached(
        key: String,
        position: Long,
        length: Long,
    ): Boolean = withActiveDelegate { it.isCached(key, position, length) }

    override fun release() = releaseInternal(suspendForMigration = false)

    fun releaseForMigration() = releaseInternal(suspendForMigration = true)

    fun resumeAfterMigration() {
        lock.withLock {
            migrationSuspended = false
            releaseFinished.signalAll()
        }
    }

    private fun releaseInternal(suspendForMigration: Boolean) {
        val toRelease =
            lock.withLock {
                if (suspendForMigration) {
                    migrationSuspended = true
                }
                while (releasing || retiringHolder != null) {
                    releaseFinished.awaitUninterruptibly()
                }
                val existing = currentHolder ?: return
                currentHolder = null
                existing.retired = true
                retiringHolder = existing
                while (existing.activeCalls > 0) {
                    releaseFinished.awaitUninterruptibly()
                }
                releasing = true
                existing
            }
        try {
            toRelease.cache.release()
        } finally {
            lock.withLock {
                if (retiringHolder === toRelease) {
                    retiringHolder = null
                }
                releasing = false
                releaseFinished.signalAll()
            }
        }
    }
}

internal fun Cache.mightHaveCachedData(cacheDirectory: File): Boolean {
    if (this is LazyCache<*>) {
        val initializedSpace = runCatching { cacheSpaceIfInitialized() }.getOrNull()
        if (initializedSpace != null) {
            return initializedSpace > 0L
        }
        return cacheDirectory.hasNonEmptyFile()
    }
    return runCatching { cacheSpace > 0L }.getOrDefault(true)
}

internal fun File.hasNonEmptyFile(): Boolean =
    runCatching {
        if (!exists() || !isDirectory) return@runCatching false
        walkTopDown().any { file -> file.isFile && file.length() > 0L }
    }.getOrDefault(true)

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Singleton
    @Provides
    fun provideDatabase(
        @ApplicationContext context: Context,
    ): MusicDatabase = InternalDatabase.newInstance(context)

    @Singleton
    @Provides
    fun provideDatabaseProvider(
        @ApplicationContext context: Context,
    ): DatabaseProvider = StandaloneDatabaseProvider(context)

    @Singleton
    @Provides
    fun providePlayerCacheEvictor(
        @ApplicationContext context: Context,
    ): DynamicLruCacheEvictor =
        DynamicLruCacheEvictor(
            initialMaxBytes = cacheLimitMegabytesToMaxBytes(context.dataStore.get(MaxSongCacheSizeKey, 1024)),
        )

    @Singleton
    @Provides
    @PlayerCache
    fun providePlayerCache(
        @ApplicationContext context: Context,
        databaseProvider: DatabaseProvider,
        cacheInvalidationSignal: CacheInvalidationSignal,
        playerCacheEvictor: DynamicLruCacheEvictor,
    ): Cache =
        LazyCache {
            SimpleCache(
                StorageLocationRepository.cacheDirectory(context, StorageFolderKind.SONG_CACHE),
                NotifyingCacheEvictor(
                    CacheCompletionTimestampEvictor(playerCacheEvictor.createSessionEvictor()),
                    cacheInvalidationSignal::notifyChanged,
                ),
                databaseProvider,
            )
        }

    @Singleton
    @Provides
    @DownloadCache
    fun provideDownloadCache(
        @ApplicationContext context: Context,
        databaseProvider: DatabaseProvider,
        cacheInvalidationSignal: CacheInvalidationSignal,
    ): Cache =
        LazyCache {
            SimpleCache(
                StorageLocationRepository.cacheDirectory(context, StorageFolderKind.DOWNLOADS),
                NotifyingCacheEvictor(NoOpCacheEvictor(), cacheInvalidationSignal::notifyChanged),
                databaseProvider,
            )
        }
}
