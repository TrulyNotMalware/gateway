package dev.notypie.gateway.service

import dev.notypie.gateway.modules.redis.RedisModule
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.springframework.stereotype.Service

@Service
class BlacklistService(
    private val redisModule: RedisModule,
) {
    companion object {
        private const val BLACKLIST_KEY_PREFIX = "blacklist:"
        private const val IP_BLACKLIST_KEY = "${BLACKLIST_KEY_PREFIX}ip:"
        private const val USER_BLACKLIST_KEY = "${BLACKLIST_KEY_PREFIX}user:"

        // Digests live under their own prefix: a plaintext key written under the old `api_key:`
        // prefix (before keys were hashed) can then never be shown as if it were a digest.
        private const val API_KEY_BLACKLIST_KEY = "${BLACKLIST_KEY_PREFIX}api_key_sha256:"

        private const val DIGEST_LABEL = "sha256:"

        /** Hard ceiling on the entries one admin listing returns (and reads value + TTL for). */
        const val MAX_LIST_LIMIT: Int = 500
    }

    /**
     * Key namespace per type. These prefixes are a wire format: entries written by an earlier
     * build (or by hand) must keep resolving, so do not rename them.
     */
    fun prefixOf(type: BlacklistType): String =
        when (type) {
            BlacklistType.IP -> IP_BLACKLIST_KEY
            BlacklistType.USER -> USER_BLACKLIST_KEY
            BlacklistType.API_KEY -> API_KEY_BLACKLIST_KEY
        }

    /**
     * An API key is stored as its SHA-256 digest, so the key itself never reaches Redis, a listing or
     * a log. Callers pass the plaintext key; hashing happens only here.
     */
    private fun keyOf(type: BlacklistType, value: String): String =
        when (type) {
            BlacklistType.IP, BlacklistType.USER -> "${prefixOf(type)}$value"
            BlacklistType.API_KEY -> "${prefixOf(type)}${apiKeyDigest(value)}"
        }

    /** How a value is shown in responses and logs: an API key only as `sha256:<digest>`. */
    fun displayValue(type: BlacklistType, value: String): String =
        when (type) {
            BlacklistType.IP, BlacklistType.USER -> value
            BlacklistType.API_KEY -> "$DIGEST_LABEL${apiKeyDigest(value)}"
        }

    /** A stored key suffix as shown: an API-key suffix is already the digest. */
    private fun displayStored(type: BlacklistType, suffix: String): String =
        when (type) {
            BlacklistType.IP, BlacklistType.USER -> suffix
            BlacklistType.API_KEY -> "$DIGEST_LABEL$suffix"
        }

    suspend fun addIpToBlacklist(ip: String, ttlSeconds: Long? = null) =
        redisModule.set(keyOf(BlacklistType.IP, ip), "1", ttlSeconds)

    suspend fun addUserToBlacklist(userId: String, reason: String, ttlSeconds: Long? = null) =
        redisModule.set(keyOf(BlacklistType.USER, userId), reason, ttlSeconds)

    suspend fun addApiKeyToBlacklist(apiKey: String, reason: String, ttlSeconds: Long? = null) =
        redisModule.set(keyOf(BlacklistType.API_KEY, apiKey), reason, ttlSeconds)

    /** Uniform write path used by the admin endpoint; the typed helpers above stay for callers. */
    suspend fun add(
        type: BlacklistType,
        value: String,
        reason: String,
        ttlSeconds: Long? = null,
    ): Boolean {
        // Redis refuses a non-positive TTL while the in-memory store would keep the entry forever.
        require(
            ttlSeconds == null || ttlSeconds > 0,
        ) { "ttlSeconds must be null (no expiry) or positive, was $ttlSeconds" }
        return redisModule.set(key = keyOf(type, value), value = reason, ttlSeconds = ttlSeconds)
    }

    /**
     * Admin write that never replaces an existing entry (`SET NX`): true when stored, false when
     * the value is already blacklisted. A store failure is thrown.
     */
    suspend fun addIfAbsent(
        type: BlacklistType,
        value: String,
        reason: String,
        ttlSeconds: Long? = null,
    ): Boolean {
        require(
            ttlSeconds == null || ttlSeconds > 0,
        ) { "ttlSeconds must be null (no expiry) or positive, was $ttlSeconds" }
        return redisModule.setIfAbsent(key = keyOf(type, value), value = reason, ttlSeconds = ttlSeconds)
    }

    /** The current entry for [value], or null when there is none. The value is shown as [displayValue]. */
    suspend fun find(type: BlacklistType, value: String): Entry? {
        val key = keyOf(type, value)
        val reason = redisModule.get(key)
        val ttlSeconds = redisModule.remainingTtl(key)
        return if (reason == null && ttlSeconds == -2L) {
            null
        } else {
            Entry(value = displayValue(type, value), reason = reason, ttlSeconds = ttlSeconds)
        }
    }

    /** @return true when an entry existed and was removed. A store failure is thrown. */
    suspend fun remove(type: BlacklistType, value: String): Boolean = redisModule.delete(keyOf(type, value))

    /** The entries of [listing], for callers that do not need the truncation flag. */
    suspend fun list(type: BlacklistType, limit: Int): List<Entry> = listing(type, limit).entries

    /**
     * Admin listing. SCAN-backed and capped at [limit] (clamped to `1..MAX_LIST_LIMIT`) — never
     * call this from the request path. Returns the bare values with the key prefix stripped; API
     * keys as `sha256:<digest>`.
     *
     * One extra key is requested so `truncated` means "more entries exist": comparing the size with
     * the limit called an exact fit truncated, and comparing it with an unclamped limit missed a cut.
     */
    suspend fun listing(type: BlacklistType, limit: Int): Listing {
        val prefix = prefixOf(type)
        val effectiveLimit = limit.coerceIn(1, MAX_LIST_LIMIT)
        val keys = redisModule.scanKeys("$prefix*", effectiveLimit + 1)
        val entries =
            keys.take(effectiveLimit).map { key ->
                Entry(
                    value = displayStored(type, key.removePrefix(prefix)),
                    reason = redisModule.get(key),
                    ttlSeconds = redisModule.remainingTtl(key),
                )
            }
        return Listing(entries = entries, truncated = keys.size > effectiveLimit)
    }

    suspend fun isBlacklisted(type: BlacklistType, value: String): Boolean = redisModule.exists(keyOf(type, value))

    /**
     * [apiKey] must already be allowlist-validated by the caller — an arbitrary client-supplied
     * header value has no business creating Redis lookups.
     */
    suspend fun isAnyBlacklisted(ip: String, userId: String?, apiKey: String? = null): Boolean =
        coroutineScope {
            val checks = mutableListOf<Deferred<Boolean>>()

            ip.let { checks.add(async { isBlacklisted(BlacklistType.IP, it) }) }
            userId?.let { checks.add(async { isBlacklisted(BlacklistType.USER, it) }) }
            apiKey?.let { checks.add(async { isBlacklisted(BlacklistType.API_KEY, it) }) }

            if (checks.isEmpty()) {
                false
            } else {
                checks.awaitAll().any { it }
            }
        }

    /**
     * One blacklist row as the admin endpoint reports it.
     * `ttlSeconds` follows Redis conventions: -1 = no expiry, -2 = key missing.
     */
    data class Entry(
        val value: String,
        val reason: String?,
        val ttlSeconds: Long,
    )

    data class Listing(
        val entries: List<Entry>,
        val truncated: Boolean,
    )
}

enum class BlacklistType {
    IP,
    USER,
    API_KEY,
}
