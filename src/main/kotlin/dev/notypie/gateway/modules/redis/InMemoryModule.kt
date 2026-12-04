package dev.notypie.gateway.modules.redis

import jakarta.annotation.PostConstruct
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.springframework.beans.factory.DisposableBean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class InMemoryModule :
    RedisModule,
    CoroutineScope,
    DisposableBean {
    private data class CacheEntry(
        val value: String,
        val expiresAtMillis: Long? = null,
    ) {
        val isExpired: Boolean
            get() = expiresAtMillis?.let { System.currentTimeMillis() > it } ?: false
    }

    companion object {
        const val CLEANING_INTERVAL_MINUTES = 5L
    }

    private val job = SupervisorJob()
    override val coroutineContext: CoroutineContext = Dispatchers.Default + job

    @PostConstruct
    fun startCleanupTask() {
        launch {
            while (isActive) {
                delay(timeMillis = TimeUnit.MINUTES.toMillis(CLEANING_INTERVAL_MINUTES))
                cleanupExpiredEntries()
            }
        }
    }

    override fun destroy() {
        job.cancel()
        cache.clear()
    }

    private fun cleanupExpiredEntries() {
        val now = System.currentTimeMillis()
        cache.entries
            .filter { (_, entry) -> entry.expiresAtMillis?.let { it <= now } ?: false }
            // Only the expired entry itself: a key rewritten since the filter (setIfAbsent after
            // expiry) must survive.
            .forEach { (key, entry) -> cache.remove(key, entry) }
    }

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolve(key: String): CacheEntry? {
        val entry = cache[key] ?: return null
        return if (entry.isExpired) {
            // Remove only if the same entry (avoid races)
            cache.remove(key, entry)
            null
        } else {
            entry
        }
    }

    override suspend fun increment(key: String, count: Long, ttlSeconds: Long): Long =
        cache
            .compute(key) { _, old ->
                // An expired entry is a closed window: start a new one, as Redis would after the
                // key expired. Carrying it over kept counting against a deadline already past.
                val live = old?.takeUnless { it.isExpired }
                val expiresAt =
                    live?.expiresAtMillis ?: (System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(ttlSeconds))
                val oldValue = live?.value?.toLongOrNull() ?: 0L
                val newValue = oldValue + count
                CacheEntry(newValue.toString(), expiresAt)
            }?.value
            ?.toLongOrNull() ?: 0L

    override suspend fun remainingTtl(key: String): Long {
        val entry = resolve(key) ?: return -2
        val expiresAt = entry.expiresAtMillis ?: return -1
        val ttlMillis = expiresAt - System.currentTimeMillis()
        return if (ttlMillis <= 0) {
            cache.remove(key, entry)
            -2
        } else {
            TimeUnit.MILLISECONDS.toSeconds(ttlMillis)
        }
    }

    override suspend fun set(key: String, value: String, ttlSeconds: Long?): Boolean {
        cache[key] = CacheEntry(value, expiryFor(ttlSeconds))
        return true
    }

    private fun expiryFor(ttlSeconds: Long?): Long? =
        ttlSeconds
            ?.takeIf { it > 0 }
            ?.let { System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(it) }

    override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean {
        val candidate = CacheEntry(value, expiryFor(ttlSeconds))
        var stored = false
        cache.compute(key) { _, old ->
            // An expired entry is absent, as it would be in Redis.
            if (old == null || old.isExpired) {
                stored = true
                candidate
            } else {
                old
            }
        }
        return stored
    }

    override suspend fun get(key: String): String? = resolve(key)?.value

    override suspend fun exists(key: String): Boolean = resolve(key) != null

    override suspend fun delete(key: String): Boolean = cache.remove(key) != null

    override suspend fun scanKeys(pattern: String, limit: Int): List<String> {
        val regex = globToRegex(pattern)
        return cache.keys
            .asSequence()
            .filter { regex.matches(it) }
            // resolve() drops (and evicts) entries whose TTL has passed, so an expired
            // blacklist entry never shows up in the admin listing.
            .filter { resolve(it) != null }
            .take(limit)
            .toList()
    }

    /** Supports the Redis glob subset the callers actually use: `*` and `?`. */
    private fun globToRegex(pattern: String): Regex =
        pattern
            .map { ch ->
                when (ch) {
                    '*' -> ".*"
                    '?' -> "."
                    else -> Regex.escape(ch.toString())
                }
            }.joinToString(separator = "", prefix = "^", postfix = "$")
            .toRegex()
}
