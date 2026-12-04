package dev.notypie.gateway.modules.redis

import dev.notypie.gateway.configurations.RedisFailureMode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.redisson.api.RAtomicLongReactive
import org.redisson.api.RBucketReactive
import org.redisson.api.RKeysReactive
import org.redisson.api.RScript
import org.redisson.api.RScriptReactive
import org.redisson.api.RedissonReactiveClient
import org.redisson.api.options.KeysScanOptions
import org.redisson.client.RedisException
import org.redisson.client.codec.Codec
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pins the module's own dispatch around the Redisson client (TTL sentinels, cancellation) with a
 * mocked client. Redis semantics — the Lua script, real expiry — still need a live Redis.
 */
class ReactiveRedissonClientModuleSpec :
    BehaviorSpec({

        given("delete, setIfAbsent and get against a failing Redis") {
            val bucket = mockk<RBucketReactive<String>>()
            every { bucket.get() } returns Mono.error(IllegalStateException("redis down"))
            every { bucket.delete() } returns Mono.error(IllegalStateException("redis down"))
            every { bucket.setIfAbsent(any(), any<Duration>()) } returns Mono.error(IllegalStateException("redis down"))
            val client = mockk<RedissonReactiveClient>()
            every { client.getBucket<String>(any<String>()) } returns bucket
            val registry = SimpleMeterRegistry()
            val module = ReactiveRedissonClientModule(client, meterRegistry = registry)

            `when`("each is called") {
                val deleteError = shouldThrow<IllegalStateException> { module.delete("blacklist:ip:1.2.3.4") }
                val setError = shouldThrow<IllegalStateException> { module.setIfAbsent("k", "v", 60) }
                val getError = shouldThrow<IllegalStateException> { module.get("k") }
                then("the failure is thrown, not reported as 'no such key', and counted") {
                    getError.message shouldBe "redis down"
                    registry
                        .counter(
                            "gateway.redis.operation.failures",
                            "operation",
                            "get",
                            "failureMode",
                            "FAIL_OPEN",
                        ).count() shouldBe
                        1.0
                    deleteError.message shouldBe "redis down"
                    setError.message shouldBe "redis down"
                    registry
                        .counter(
                            "gateway.redis.operation.failures",
                            "operation",
                            "delete",
                            "failureMode",
                            "FAIL_OPEN",
                        ).count() shouldBe
                        1.0
                    registry
                        .counter(
                            "gateway.redis.operation.failures",
                            "operation",
                            "setIfAbsent",
                            "failureMode",
                            "FAIL_OPEN",
                        ).count() shouldBe
                        1.0
                }
            }
        }

        given("get on a value the codec cannot decode, or one that is not a string") {
            // What JsonJackson3Codec throws for a value set by hand with `redis-cli SET k manual`.
            val decodeError = runCatching { JsonMapper().readValue("manual", Any::class.java) }.exceptionOrNull()
            val raw = mockk<RBucketReactive<Any>>()
            every { raw.get() } returns Mono.error(checkNotNull(decodeError))
            val wrapped = mockk<RBucketReactive<Any>>()
            every { wrapped.get() } returns Mono.error(RedisException("decode failed", decodeError))
            val number = mockk<RBucketReactive<Any>>()
            every { number.get() } returns Mono.just(1)
            val client = mockk<RedissonReactiveClient>()
            every { client.getBucket<Any>("raw") } returns raw
            every { client.getBucket<Any>("wrapped") } returns wrapped
            every { client.getBucket<Any>("number") } returns number
            val registry = SimpleMeterRegistry()
            val module = ReactiveRedissonClientModule(client, meterRegistry = registry)

            `when`("each is read") {
                val results = listOf(module.get("raw"), module.get("wrapped"), module.get("number"))
                then("an undecodable value reads as no reason, not as an outage, and a number as its text") {
                    results shouldBe listOf(null, null, "1")
                    registry.find("gateway.redis.operation.failures").counter() shouldBe null
                }
            }
        }

        given("setIfAbsent against a working Redis") {
            val bucket = mockk<RBucketReactive<String>>()
            every { bucket.setIfAbsent("v", Duration.ofSeconds(60)) } returns Mono.just(false)
            every { bucket.setIfAbsent("v") } returns Mono.just(true)
            val client = mockk<RedissonReactiveClient>()
            every { client.getBucket<String>(any<String>()) } returns bucket
            val module = ReactiveRedissonClientModule(client, meterRegistry = SimpleMeterRegistry())

            `when`("it is called with and without a TTL") {
                val withTtl = module.setIfAbsent("k", "v", 60)
                val withoutTtl = module.setIfAbsent("k", "v", null)
                then("the TTL reaches Redis as a Duration and the NX answer is returned as is") {
                    withTtl shouldBe false
                    withoutTtl shouldBe true
                }
            }
        }

        given("scanKeys over a keyspace with more matches than the limit") {
            // Redisson 4.8.0's reactive getKeys ignores KeysScanOptions.limit, so the module itself
            // must stop the scan. The fake emits duplicates, as Redis SCAN may.
            val cancelled = AtomicBoolean(false)
            val keys = mockk<RKeysReactive>()
            every { keys.getKeys(any<KeysScanOptions>()) } returns
                Flux
                    .fromIterable(listOf("k1", "k1", "k2", "k3") + (4..50).map { "k$it" })
                    .doOnCancel { cancelled.set(true) }
            val client = mockk<RedissonReactiveClient>()
            every { client.keys } returns keys

            `when`("three keys are requested") {
                val result =
                    ReactiveRedissonClientModule(
                        client,
                        meterRegistry = SimpleMeterRegistry(),
                    ).scanKeys("k*", 3)
                then("three distinct keys come back and the scan is cancelled") {
                    result shouldBe listOf("k1", "k2", "k3")
                    cancelled.get() shouldBe true
                }
            }
        }

        given("remainingTtl") {
            fun moduleReturningTtl(millis: Long): ReactiveRedissonClientModule {
                val atomic = mockk<RAtomicLongReactive>()
                every { atomic.remainTimeToLive() } returns Mono.just(millis)
                val client = mockk<RedissonReactiveClient>()
                every { client.getAtomicLong(any<String>()) } returns atomic
                return ReactiveRedissonClientModule(client, meterRegistry = SimpleMeterRegistry())
            }

            `when`("Redis reports a missing key (-2) or a key without expiry (-1)") {
                val missing = moduleReturningTtl(-2L).remainingTtl("k")
                val noExpiry = moduleReturningTtl(-1L).remainingTtl("k")
                then("the sentinels are passed through instead of being divided into 0") {
                    missing shouldBe -2L
                    noExpiry shouldBe -1L
                }
            }

            `when`("Redis reports a TTL in milliseconds") {
                val seconds = moduleReturningTtl(42_500L).remainingTtl("k")
                then("it is converted to whole seconds") {
                    seconds shouldBe 42L
                }
            }
        }

        given("increment in HYBRID_IN_MEMORY mode when the client fails with a CancellationException") {
            // An internally cancelled future surfaces as an error while the caller is still active.
            val script = mockk<RScriptReactive>()
            every {
                script.eval<Long>(
                    any<RScript.Mode>(),
                    any<String>(),
                    any<RScript.ReturnType>(),
                    any<List<Any>>(),
                    *anyVararg(),
                )
            } returns Mono.error(CancellationException("cancelled inside the client"))
            val client = mockk<RedissonReactiveClient>()
            every { client.getScript(any<Codec>()) } returns script
            val fallback = InMemoryRateLimitFallback()
            val module =
                ReactiveRedissonClientModule(client, RedisFailureMode.HYBRID_IN_MEMORY, fallback, SimpleMeterRegistry())

            `when`("the call fails while the coroutine is still active") {
                val count = module.increment("rate_limit:ip:5.6.7.8", 1, 60)
                then("it is a Redis failure: the in-memory fallback counts the request") {
                    count shouldBe 1L
                    fallback.remainingTtl("rate_limit:ip:5.6.7.8") shouldBeGreaterThan 0L
                }
            }
        }

        given("the Redis failure counter") {
            fun scriptReturning(result: Mono<Long>): RedissonReactiveClient {
                val script = mockk<RScriptReactive>()
                every {
                    script.eval<Long>(
                        any<RScript.Mode>(),
                        any<String>(),
                        any<RScript.ReturnType>(),
                        any<List<Any>>(),
                        *anyVararg(),
                    )
                } returns result
                val client = mockk<RedissonReactiveClient>()
                every { client.getScript(any<Codec>()) } returns script
                return client
            }
            val tags = arrayOf("operation", "increment", "failureMode", "HYBRID_IN_MEMORY")

            `when`("an increment fails") {
                val registry = SimpleMeterRegistry()
                ReactiveRedissonClientModule(
                    scriptReturning(Mono.error(IllegalStateException("redis down"))),
                    RedisFailureMode.HYBRID_IN_MEMORY,
                    InMemoryRateLimitFallback(),
                    registry,
                ).increment("rate_limit:ip:7.7.7.7", 1, 60)
                then("gateway.redis.operation.failures is counted with the operation and stance") {
                    registry.counter("gateway.redis.operation.failures", *tags).count() shouldBe 1.0
                }
            }

            `when`("an increment fails while the metrics registry itself throws") {
                val throwingRegistry =
                    SimpleMeterRegistry().apply {
                        config().meterFilter(
                            object : MeterFilter {
                                override fun map(id: Meter.Id): Meter.Id =
                                    if (id.name.startsWith("gateway.redis")) error("metrics backend down") else id
                            },
                        )
                    }
                val count =
                    ReactiveRedissonClientModule(
                        scriptReturning(Mono.error(IllegalStateException("redis down"))),
                        RedisFailureMode.HYBRID_IN_MEMORY,
                        InMemoryRateLimitFallback(),
                        throwingRegistry,
                    ).increment("rate_limit:ip:7.7.7.9", 1, 60)
                then("the in-memory fallback still counts the request — the metric cannot replace it") {
                    count shouldBe 1L
                }
            }

            `when`("an increment is cancelled by the caller's deadline") {
                val registry = SimpleMeterRegistry()
                val module =
                    ReactiveRedissonClientModule(
                        scriptReturning(Mono.never()),
                        RedisFailureMode.HYBRID_IN_MEMORY,
                        InMemoryRateLimitFallback(),
                        registry,
                    )
                shouldThrow<TimeoutCancellationException> {
                    withTimeout(100) { module.increment("rate_limit:ip:7.7.7.8", 1, 60) }
                }
                then("nothing is counted — cancellation is not a Redis failure") {
                    registry.find("gateway.redis.operation.failures").counter() shouldBe null
                }
            }
        }

        given("increment in HYBRID_IN_MEMORY mode while Redis does not answer") {
            val script = mockk<RScriptReactive>()
            every {
                script.eval<Long>(
                    any<RScript.Mode>(),
                    any<String>(),
                    any<RScript.ReturnType>(),
                    any<List<Any>>(),
                    *anyVararg(),
                )
            } returns Mono.never()
            val client = mockk<RedissonReactiveClient>()
            every { client.getScript(any<Codec>()) } returns script
            val fallback = InMemoryRateLimitFallback()
            val module =
                ReactiveRedissonClientModule(client, RedisFailureMode.HYBRID_IN_MEMORY, fallback, SimpleMeterRegistry())

            `when`("the caller's deadline cancels the call") {
                shouldThrow<TimeoutCancellationException> {
                    withTimeout(100) { module.increment("rate_limit:ip:1.2.3.4", 1, 60) }
                }
                then("the cancellation propagates and the in-memory fallback is not touched") {
                    fallback.remainingTtl("rate_limit:ip:1.2.3.4") shouldBe -2L
                }
            }
        }
    })
