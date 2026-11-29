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
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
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
    private val lock = ReentrantLock()
    private val releaseFinished = lock.newCondition()
    private var releasing = false

    @Volatile private var cache: T? = null

    private fun delegate(): T =
        cache ?: lock.withLock {
            while (releasing) {
                releaseFinished.awaitUninterruptibly()
            }
            cache ?: create().also { cache = it }
        }

    override fun addListener(
        key: String,
        listener: Cache.Listener,
    ) = delegate().addListener(key, listener)

    override fun removeListener(
        key: String,
        listener: Cache.Listener,
    ) = delegate().removeListener(key, listener)

    override fun getCachedSpans(key: String): NavigableSet<CacheSpan> = delegate().getCachedSpans(key)

    override fun getKeys(): NavigableSet<String> = TreeSet(delegate().keys)

    override fun getCacheSpace(): Long = delegate().cacheSpace

    override fun getUid(): Long = delegate().uid

    override fun getCachedLength(
        key: String,
        position: Long,
        length: Long,
    ): Long = delegate().getCachedLength(key, position, length)

    override fun getCachedBytes(
        key: String,
        position: Long,
        length: Long,
    ): Long = delegate().getCachedBytes(key, position, length)

    override fun applyContentMetadataMutations(
        key: String,
        mutations: ContentMetadataMutations,
    ) = delegate().applyContentMetadataMutations(key, mutations)

    override fun getContentMetadata(key: String): ContentMetadata = delegate().getContentMetadata(key)

    override fun startReadWrite(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan = delegate().startReadWrite(key, position, length)

    override fun startReadWriteNonBlocking(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? = delegate().startReadWriteNonBlocking(key, position, length)

    override fun startFile(
        key: String,
        position: Long,
        maxLength: Long,
    ): File = delegate().startFile(key, position, maxLength)

    override fun commitFile(
        file: File,
        length: Long,
    ) = delegate().commitFile(file, length)

    override fun releaseHoleSpan(holeSpan: CacheSpan) = delegate().releaseHoleSpan(holeSpan)

    override fun removeSpan(span: CacheSpan) = delegate().removeSpan(span)

    override fun removeResource(key: String) = delegate().removeResource(key)

    override fun isCached(
        key: String,
        position: Long,
        length: Long,
    ): Boolean = delegate().isCached(key, position, length)

    override fun release() {
        val released =
            lock.withLock {
                while (releasing) {
                    releaseFinished.awaitUninterruptibly()
                }
                val existing = cache ?: return
                cache = null
                releasing = true
                existing
            }
        try {
            released.release()
        } finally {
            lock.withLock {
                releasing = false
                releaseFinished.signalAll()
            }
        }
    }
}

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
    @PlayerCache
    fun providePlayerCache(
        @ApplicationContext context: Context,
        databaseProvider: DatabaseProvider,
        cacheInvalidationSignal: CacheInvalidationSignal,
    ): Cache =
        LazyCache {
            val cacheSize = context.dataStore.get(MaxSongCacheSizeKey, 1024)
            val evictor =
                when (cacheSize) {
                    -1 -> NoOpCacheEvictor()
                    else -> LeastRecentlyUsedCacheEvictor(cacheSizeMegabytesToBytes(cacheSize))
                }
            SimpleCache(
                StorageLocationRepository.cacheDirectory(context, StorageFolderKind.SONG_CACHE),
                NotifyingCacheEvictor(evictor, cacheInvalidationSignal::notifyChanged),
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

private const val CacheSizeBytesPerMegabyte = 1024L * 1024L

private fun cacheSizeMegabytesToBytes(sizeMegabytes: Int): Long = sizeMegabytes.toLong().coerceAtLeast(0L) * CacheSizeBytesPerMegabyte
