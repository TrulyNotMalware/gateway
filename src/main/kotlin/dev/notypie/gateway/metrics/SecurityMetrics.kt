package dev.notypie.gateway.metrics

import dev.notypie.gateway.configurations.RedisFailureMode
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.Clock
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Micrometer instrumentation for the security path, scraped at `:8081/actuator/prometheus`.
 *
 * These exist because the block/allow decision and the Redis-failure fallback were previously
 * observable only in logs, which cannot be alerted on. In particular a `HYBRID_IN_MEMORY`
 * deployment absorbs a Redis outage silently — the request still succeeds — so without
 * [recordCheckFailure] and the module-level failure counter there is no signal at all that the
 * shared counters have stopped working.
 *
 * Every recording method swallows its own failure (a throwing `MeterFilter`, a registry error):
 * these calls sit inside `SecurityFilter`'s decision, and a metrics fault must neither fail the
 * request nor turn a block into an allow.
 */
@Component
class SecurityMetrics(
    private val registry: MeterRegistry,
) {
    private val logger = KotlinLogging.logger {}

    /** Meters whose failure has been logged at WARN; later failures go to DEBUG, so a broken registry does not log on every request. */
    private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** A request was refused. `reason` matches the audit log's `reason=` field. */
    fun recordBlock(reason: String): Unit =
        guarded(BLOCKS) {
            registry.counter(BLOCKS, "reason", reason).increment()
        }

    /**
     * The parallel security check itself timed out or threw, and the configured stance decided
     * the outcome. `kind` is `timeout` or `exception`; `outcome` is `allowed` or `denied`.
     */
    fun recordCheckFailure(kind: String, mode: RedisFailureMode, allowed: Boolean): Unit =
        guarded(CHECK_FAILURES) {
            registry
                .counter(
                    CHECK_FAILURES,
                    "kind",
                    kind,
                    "failureMode",
                    mode.name,
                    "outcome",
                    if (allowed) "allowed" else "denied",
                ).increment()
        }

    /**
     * Wall time of the blacklist + rate-limit check. Feeds the judgement on whether
     * `security.timeout-ms` is set anywhere near the real latency distribution.
     */
    fun startCheckTimer(): Timer.Sample =
        try {
            Timer.start(registry)
        } catch (e: Exception) {
            reportFailure(CHECK_DURATION, e)
            Timer.start(Clock.SYSTEM)
        }

    fun stopCheckTimer(sample: Timer.Sample, outcome: String): Unit =
        guarded(CHECK_DURATION) {
            sample.stop(
                Timer
                    .builder(CHECK_DURATION)
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    // Bounded so the histogram does not publish Micrometer's default 1 ms–30 s buckets
                    // per outcome on every pod; checks are cut at security.timeout-ms (1 s in prod).
                    .minimumExpectedValue(Duration.ofMillis(1))
                    .maximumExpectedValue(Duration.ofSeconds(5))
                    .register(registry),
            )
        }

    private inline fun guarded(meter: String, record: () -> Unit) {
        try {
            record()
        } catch (e: Exception) {
            reportFailure(meter, e)
        }
    }

    private fun reportFailure(meter: String, e: Exception) {
        if (warned.add(meter)) {
            logger.warn(e) { "metric $meter not recorded (further failures are logged at DEBUG)" }
        } else {
            logger.debug(e) { "metric $meter not recorded" }
        }
    }

    companion object {
        const val BLOCKS: String = "gateway.security.blocks"
        const val CHECK_FAILURES: String = "gateway.security.check.failures"
        const val CHECK_DURATION: String = "gateway.security.check.duration"
    }
}
