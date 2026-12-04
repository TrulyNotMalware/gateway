package dev.notypie.gateway.service

import dev.notypie.gateway.modules.redis.RedisModule
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.springframework.stereotype.Service

@Service
class RateLimitService(
    private val redisModule: RedisModule,
) {
    companion object {
        private const val RATE_LIMIT_KEY_PREFIX = "rate_limit:"
        private const val IP_RATE_LIMIT_KEY = "${RATE_LIMIT_KEY_PREFIX}ip:"
        private const val USER_RATE_LIMIT_KEY = "${RATE_LIMIT_KEY_PREFIX}user:"
        private const val ENDPOINT_RATE_LIMIT_KEY = "${RATE_LIMIT_KEY_PREFIX}endpoint:"
        private const val LOGIN_RATE_LIMIT_KEY = "${RATE_LIMIT_KEY_PREFIX}login:"
        private const val API_KEY_RATE_LIMIT_KEY = "${RATE_LIMIT_KEY_PREFIX}api_key:"
    }

    /**
     * Per-API-key limit under its own prefix so it never collides with the IP counter.
     *
     * The caller ([dev.notypie.gateway.filters.global.SecurityFilter]) only reaches this for keys
     * listed in `app.config.security.allowed-api-keys` — an unrecognised key must not be given a
     * counter, or a client could mint a fresh bucket per request with a random header. Goes
     * through the same `redisModule.increment` path, so `redisFailureMode` / HYBRID fallback
     * applies identically.
     */
    suspend fun checkApiKeyRateLimit(
        apiKey: String,
        maxRequests: Long = 1000,
        windowSeconds: Long = 60,
    ): RateLimitResult {
        // The digest, not the key: a failed increment logs its Redis key.
        val key = "$API_KEY_RATE_LIMIT_KEY${apiKeyDigest(apiKey)}"
        return checkRateLimit(key, maxRequests, windowSeconds)
    }

    /**
     * Dedicated tight limit for the pre-auth login endpoint, keyed by IP under its own prefix
     * so it never collides with the generic IP counter. Goes through the same `redisModule.increment`
     * path, so `redisFailureMode` / HYBRID fallback applies identically.
     */
    suspend fun checkLoginRateLimit(ip: String, maxRequests: Long = 10, windowSeconds: Long = 60): RateLimitResult {
        val key = "$LOGIN_RATE_LIMIT_KEY$ip"
        return checkRateLimit(key, maxRequests, windowSeconds)
    }

    suspend fun checkIpRateLimit(ip: String, maxRequests: Long = 1000, windowSeconds: Long = 60): RateLimitResult {
        val key = "$IP_RATE_LIMIT_KEY$ip"
        return checkRateLimit(key, maxRequests, windowSeconds)
    }

    suspend fun checkUserRateLimit(userId: String, maxRequests: Long = 500, windowSeconds: Long = 60): RateLimitResult {
        val key = "$USER_RATE_LIMIT_KEY$userId"
        return checkRateLimit(key, maxRequests, windowSeconds)
    }

    suspend fun checkEndpointRateLimit(
        endpoint: String,
        identifier: String,
        maxRequests: Long = 100,
        windowSeconds: Long = 60,
    ): RateLimitResult {
        val key = "$ENDPOINT_RATE_LIMIT_KEY$endpoint:$identifier"
        return checkRateLimit(key, maxRequests, windowSeconds)
    }

    suspend fun checkMultipleRateLimits(
        ip: String?,
        userId: String?,
        endpoint: String? = null,
        limits: RateLimitConfig = RateLimitConfig(),
    ): RateLimitResult =
        coroutineScope {
            val checks = mutableListOf<Deferred<RateLimitResult>>()
            ip?.let {
                checks.add(
                    async {
                        checkIpRateLimit(it, limits.ipMaxRequests, limits.windowSeconds)
                    },
                )
            }
            userId?.let {
                checks.add(
                    async {
                        checkUserRateLimit(it, limits.userMaxRequests, limits.windowSeconds)
                    },
                )
            }
            endpoint?.let { ep ->
                val identifier = userId ?: ip ?: "anonymous"
                checks.add(
                    async {
                        checkEndpointRateLimit(ep, identifier, limits.endpointMaxRequests, limits.windowSeconds)
                    },
                )
            }
            if (checks.isEmpty()) {
                RateLimitResult.allowed(Long.MAX_VALUE, -1)
            } else {
                // Not minBy { remaining }: an allowed result with remaining == 0 would tie with a
                // denied one and could hide it.
                checks.awaitAll().reduce(RateLimitResult::tighter)
            }
        }

    private suspend fun checkRateLimit(key: String, maxRequests: Long, windowSeconds: Long): RateLimitResult {
        val currentCount = redisModule.increment(key, 1, windowSeconds)
        val remaining = maxOf(0, maxRequests - currentCount)
        val ttl = redisModule.remainingTtl(key)

        return if (currentCount > maxRequests) {
            RateLimitResult.exceeded(remaining, ttl)
        } else {
            RateLimitResult.allowed(remaining, ttl)
        }
    }
}

data class RateLimitResult(
    val allowed: Boolean,
    val remaining: Long,
    val resetTimeSeconds: Long,
) {
    companion object {
        fun allowed(remaining: Long, resetTimeSeconds: Long) = RateLimitResult(true, remaining, resetTimeSeconds)

        fun exceeded(remaining: Long, resetTimeSeconds: Long) = RateLimitResult(false, remaining, resetTimeSeconds)

        /**
         * Combine two results: block if EITHER denies, otherwise carry the tighter remaining.
         * A denied result must win even when both have the same `remaining` (e.g. both 0), so check
         * `allowed` first rather than relying on `remaining` as a proxy for it.
         */
        fun tighter(a: RateLimitResult, b: RateLimitResult): RateLimitResult =
            when {
                !a.allowed -> a
                !b.allowed -> b
                else -> if (a.remaining <= b.remaining) a else b
            }
    }
}

data class RateLimitConfig(
    val ipMaxRequests: Long = 1000,
    val userMaxRequests: Long = 500,
    val endpointMaxRequests: Long = 100,
    val windowSeconds: Long = 60,
)
