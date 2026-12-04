package dev.notypie.gateway.modules.redis

interface RedisModule {
    suspend fun set(key: String, value: String, ttlSeconds: Long? = null): Boolean

    /** The value, or null when the key does not exist. A store failure is thrown. */
    suspend fun get(key: String): String?

    suspend fun exists(key: String): Boolean

    /**
     * Stores [value] only when [key] does not exist (Redis `SET NX`). True when stored, false when
     * the key already exists. A store failure is thrown, never reported as either answer.
     */
    suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long? = null): Boolean

    /**
     * True when the key existed and was removed. A store failure is thrown: an outage reported as
     * `false` reads as "there was no such entry".
     */
    suspend fun delete(key: String): Boolean

    suspend fun increment(key: String, count: Long, ttlSeconds: Long = 60): Long

    suspend fun remainingTtl(key: String): Long

    /**
     * Admin-only key lookup, backed by SCAN (never KEYS) so it does not block the server on a
     * large keyspace. Returns at most [limit] distinct keys; [limit] bounds the result, not the
     * SCAN work when matches are sparse. Ordering is unspecified and the result may be a partial
     * view of a keyspace that is changing underneath the scan.
     *
     * Only the blacklist admin endpoint uses this — the request path must never scan.
     */
    suspend fun scanKeys(pattern: String, limit: Int): List<String>
}
