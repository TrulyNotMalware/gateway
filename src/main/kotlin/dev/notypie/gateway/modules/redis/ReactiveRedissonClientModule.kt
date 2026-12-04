package dev.notypie.gateway.modules.redis

import dev.notypie.gateway.configurations.RedisFailureMode
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.redisson.api.RScript
import org.redisson.api.RedissonReactiveClient
import org.redisson.api.options.KeysScanOptions
import org.redisson.client.codec.LongCodec
import tools.jackson.core.JacksonException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

val logger = KotlinLogging.logger { }

/**
 * `runCatching` also catches `CancellationException`. A cancelled call (SecurityFilter's deadline,
 * or the client going away) is not a Redis failure: propagate the cancellation instead of logging an
 * error and dispatching by `redisFailureMode` (which, in HYBRID, counted the request in the in-memory
 * fallback after the deadline had already decided it). A `CancellationException` that arrives as an
 * error while this coroutine is still active (a future cancelled inside the client) stays a failure.
 */
private suspend fun <T> Result<T>.rethrowCancellation(): Result<T> =
    onFailure { if (it is CancellationException) currentCoroutineContext().ensureActive() }

class ReactiveRedissonClientModule(
    val client: RedissonReactiveClient,
    private val redisFailureMode: RedisFailureMode = RedisFailureMode.FAIL_OPEN,
    private val inMemoryFallback: InMemoryRateLimitFallback? = null,
    // Required: without it the outage signal (gateway.redis.operation.failures) silently disappears.
    private val meterRegistry: MeterRegistry,
) : RedisModule {
    init {
        // Configuration error rather than a runtime NPE — surface it at boot so a misconfigured
        // deployment fails fast in startup logs instead of the first Redis hiccup.
        require(redisFailureMode != RedisFailureMode.HYBRID_IN_MEMORY || inMemoryFallback != null) {
            "redisFailureMode=HYBRID_IN_MEMORY requires an InMemoryRateLimitFallback to be wired."
        }
    }

    private fun bucket(key: String) = client.getBucket<String>(key)

    override suspend fun set(key: String, value: String, ttlSeconds: Long?): Boolean =
        runCatching {
            val op =
                ttlSeconds?.let { bucket(key).set(value, Duration.ofSeconds(it)) }
                    ?: bucket(key).set(value)
            op.awaitFirstOrNull()
        }.rethrowCancellation()
            .onFailure { ex ->
                logger.error { "Failed to set key=$key ttlSeconds=$ttlSeconds, exception=${ex.message}" }
            }.isSuccess

    // Not swallowed: only the blacklist admin path reads values, and a null there reads as "no such
    // entry" (a replace would then audit the overwritten ban as `previousReason=none`). A value the
    // codec cannot decode (written by hand with redis-cli, not as JSON) is unreadable, not an outage.
    override suspend fun get(key: String): String? =
        runCatching {
            client
                .getBucket<Any>(key)
                .get()
                .awaitFirstOrNull()
                ?.toString()
        }.rethrowCancellation()
            .recoverCatching { ex ->
                if (generateSequence(ex) { it.cause }.none { it is JacksonException }) throw ex
                logger.warn { "Value of key=$key is not decodable, exception=${ex.message}" }
                null
            }.onFailure { ex ->
                countRedisFailure("get")
                logger.error { "Failed to get key=$key, exception=${ex.message}" }
            }.getOrThrow()

    // Deliberately NOT swallowed: `exists` backs the blacklist check. Returning a
    // fabricated `false` on Redis failure would silently disable the blacklist
    // regardless of redisFailureMode. Propagating lets SecurityFilter's
    // handleSecurityCheckFailure apply the operator's configured stance instead
    // (FAIL_CLOSED → deny, FAIL_OPEN/HYBRID → allow).
    override suspend fun exists(key: String): Boolean =
        runCatching {
            bucket(key).isExists().awaitSingle()
        }.rethrowCancellation()
            .onFailure { ex ->
                logger.error { "Failed to check exists key=$key, exception=${ex.message}" }
            }.getOrThrow()

    // Not swallowed: the admin endpoint must tell "no such entry" from "Redis is down".
    override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean =
        runCatching {
            val op =
                ttlSeconds?.let { bucket(key).setIfAbsent(value, Duration.ofSeconds(it)) }
                    ?: bucket(key).setIfAbsent(value)
            op.awaitSingle()
        }.rethrowCancellation()
            .onFailure { ex ->
                countRedisFailure("setIfAbsent")
                logger.error { "Failed to setIfAbsent key=$key ttlSeconds=$ttlSeconds, exception=${ex.message}" }
            }.getOrThrow()

    // Not swallowed: a `false` here reads as "there was no such entry" during an outage.
    override suspend fun delete(key: String): Boolean =
        runCatching {
            bucket(key).delete().awaitSingle()
        }.rethrowCancellation()
            .onFailure { ex ->
                countRedisFailure("delete")
                logger.error { "Failed to delete key=$key, exception=${ex.message}" }
            }.getOrThrow()

    // Lua script ensures INCRBY + EXPIRE are atomic: the TTL is set only on the
    // first increment of a window, and a crash between the two operations cannot
    // leave the key without a TTL.
    override suspend fun increment(key: String, count: Long, ttlSeconds: Long): Long =
        runCatching {
            client
                .getScript(LongCodec.INSTANCE)
                .eval<Long>(
                    RScript.Mode.READ_WRITE,
                    """
                    local v = redis.call('INCRBY', KEYS[1], ARGV[1])
                    if v == tonumber(ARGV[1]) then
                        redis.call('EXPIRE', KEYS[1], ARGV[2])
                    end
                    return v
                    """.trimIndent(),
                    RScript.ReturnType.LONG,
                    listOf(key),
                    count.toString(),
                    ttlSeconds.toString(),
                ).awaitSingle()
        }.rethrowCancellation()
            .onFailure { ex ->
                logger.error { "Failed to increment key=$key count=$count, exception=${ex.message}" }
            }.getOrElse {
                // Without this counter a degraded Redis is invisible: HYBRID silently absorbs the
                // failure and the request still succeeds, so nothing else signals the outage.
                countRedisFailure("increment")
                when (redisFailureMode) {
                    RedisFailureMode.FAIL_OPEN -> 0L
                    RedisFailureMode.FAIL_CLOSED -> Long.MAX_VALUE
                    RedisFailureMode.HYBRID_IN_MEMORY -> inMemoryFallback!!.increment(key, count, ttlSeconds)
                }
            }

    override suspend fun remainingTtl(key: String): Long =
        runCatching {
            val ttlMillis = client.getAtomicLong(key).remainTimeToLive().awaitSingle()
            // -2 (no key) and -1 (no expiry) are sentinels, not milliseconds: dividing turned both into 0.
            if (ttlMillis < 0) ttlMillis else ttlMillis / 1000
        }.rethrowCancellation()
            .onFailure { ex ->
                logger.error { "Failed to get remaining TTL key=$key, exception=${ex.message}" }
            }.getOrElse {
                countRedisFailure("remainingTtl")
                // FAIL_OPEN / FAIL_CLOSED both surface -2 (key missing) so the response header
                // shows "no info" rather than a fabricated TTL — only HYBRID has real per-pod
                // window state to read from.
                when (redisFailureMode) {
                    RedisFailureMode.FAIL_OPEN, RedisFailureMode.FAIL_CLOSED -> -2L
                    RedisFailureMode.HYBRID_IN_MEMORY -> inMemoryFallback!!.remainingTtl(key)
                }
            }

    // SCAN-based (Redisson iterates every master on a cluster); never KEYS. Admin path only —
    // the request path must not scan. The reactive client ignores KeysScanOptions.limit (Redisson
    // 4.8.0: RedissonKeysReactive reads only pattern, chunk size and type), so `take` is the bound:
    // it cancels the SCAN once `limit` keys have arrived. SCAN may return a key twice, hence
    // `distinct`. A sparse match can still walk the whole keyspace before `limit` keys arrive.
    override suspend fun scanKeys(pattern: String, limit: Int): List<String> =
        runCatching {
            client.keys
                .getKeys(KeysScanOptions.defaults().pattern(pattern))
                .distinct()
                .take(limit.toLong())
                .collectList()
                .awaitSingle()
        }.rethrowCancellation()
            .onFailure { ex ->
                countRedisFailure("scanKeys")
                logger.error { "Failed to scan keys pattern=$pattern, exception=${ex.message}" }
                // Deliberately NOT swallowed. Returning an empty list would render a Redis outage
                // as `count: 0`, indistinguishable from a genuinely empty blacklist — an operator
                // would read "nothing is blocked" when the truth is "we cannot tell".
            }.getOrThrow()

    /**
     * Runs inside the failure path, before the fallback. A throwing registry or MeterFilter must not
     * replace the fallback (HYBRID would lose its per-pod count) or the Redis exception, so the
     * metric's own failure is caught here and logged once.
     */
    private fun countRedisFailure(operation: String) {
        try {
            meterRegistry
                .counter(
                    "gateway.redis.operation.failures",
                    "operation",
                    operation,
                    "failureMode",
                    redisFailureMode.name,
                ).increment()
        } catch (e: Exception) {
            if (metricFailureLogged.compareAndSet(false, true)) {
                logger.warn(e) { "gateway.redis.operation.failures not recorded (further failures are not logged)" }
            }
        }
    }

    private val metricFailureLogged = AtomicBoolean(false)
}
