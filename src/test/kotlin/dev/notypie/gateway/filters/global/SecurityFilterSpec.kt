package dev.notypie.gateway.filters.global

import dev.notypie.gateway.configurations.AppConfig
import dev.notypie.gateway.configurations.RedisFailureMode
import dev.notypie.gateway.metrics.SecurityMetrics
import dev.notypie.gateway.modules.redis.InMemoryModule
import dev.notypie.gateway.modules.redis.RedisModule
import dev.notypie.gateway.service.BlacklistService
import dev.notypie.gateway.service.RateLimitService
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

class SecurityFilterSpec :
    BehaviorSpec({

        val jsonMapper: JsonMapper = JsonMapper.builder().build()
        val resolver = XForwardedRemoteAddressResolver.maxTrustedIndex(1)
        val metrics = SecurityMetrics(SimpleMeterRegistry())

        given("SecurityFilter with Blacklist=on, RateLimit=on") {
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = true,
                            enableRateLimit = true,
                            ipMaxRequests = 1,
                            userMaxRequests = 1000,
                            endpointMaxRequests = 1000,
                            windowSeconds = 60,
                        ),
                )
            val blacklist = BlacklistService(InMemoryModule())
            val rateLimit = RateLimitService(InMemoryModule())
            val filter = SecurityFilter(blacklist, rateLimit, cfg, jsonMapper, resolver, metrics)

            `when`("a single normal request arrives") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("5.5.5.5", 0)),
                    )
                var passed = false
                val chain =
                    GatewayFilterChain {
                        passed = true
                        Mono.empty()
                    }
                filter.filter(ex, chain).awaitSingleOrNull()
                then("the chain passes and RateLimit info is stamped on the response headers") {
                    passed shouldBe true
                    ex.response.headers.getFirst("X-RateLimit-Remaining") shouldNotBe null
                }
            }

            `when`("the IP is blacklisted") {
                blacklist.addIpToBlacklist("9.9.9.9")
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("9.9.9.9", 0)),
                    )
                var passed = false
                val chain =
                    GatewayFilterChain {
                        passed = true
                        Mono.empty()
                    }
                filter.filter(ex, chain).awaitSingleOrNull()
                then("the chain is blocked and 403 is returned") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.FORBIDDEN
                    val body = ex.response.bodyAsString.awaitSingleOrNull() ?: ""
                    body shouldContain "BLACKLISTED"
                }
            }

            `when`("the IP rate limit is exceeded") {
                val warmup =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("8.8.8.8", 0)),
                    )
                filter.filter(warmup, GatewayFilterChain { Mono.empty() }).awaitSingleOrNull()

                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("8.8.8.8", 0)),
                    )
                var passed = false
                val chain =
                    GatewayFilterChain {
                        passed = true
                        Mono.empty()
                    }
                filter.filter(ex, chain).awaitSingleOrNull()
                then("the second request is blocked with 429") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }
        }

        given("client IP resolution behind a proxy (XFF)") {
            // maxTrustedIndex(1) keys on the rightmost-trusted XFF entry (what istio appends),
            // ignoring any client-forged leftmost entry; with no XFF it falls back to the socket peer.
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = true,
                            enableRateLimit = true,
                            // Loose enough that only the blacklist can trip here.
                            ipMaxRequests = 100000,
                            userMaxRequests = 100000,
                            endpointMaxRequests = 100000,
                            windowSeconds = 60,
                        ),
                )

            `when`("a blacklisted real client hides behind a spoofed leftmost XFF entry") {
                val blacklist = BlacklistService(InMemoryModule())
                blacklist.addIpToBlacklist("1.1.1.1")
                val filter =
                    SecurityFilter(blacklist, RateLimitService(InMemoryModule()), cfg, jsonMapper, resolver, metrics)

                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .header("X-Forwarded-For", "9.9.9.9, 1.1.1.1")
                            .remoteAddress(InetSocketAddress("10.0.0.1", 0)),
                    )
                var passed = false
                val chain =
                    GatewayFilterChain {
                        passed = true
                        Mono.empty()
                    }
                filter.filter(ex, chain).awaitSingleOrNull()
                then("the filter keys on the trusted 1.1.1.1 and blocks it, not the forged 9.9.9.9") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.FORBIDDEN
                    val body = ex.response.bodyAsString.awaitSingleOrNull() ?: ""
                    body shouldContain "BLACKLISTED"
                }
            }

            `when`("a normal request carries a single X-Forwarded-For entry") {
                val filter =
                    SecurityFilter(
                        BlacklistService(InMemoryModule()),
                        RateLimitService(InMemoryModule()),
                        cfg,
                        jsonMapper,
                        resolver,
                        metrics,
                    )

                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .header("X-Forwarded-For", "1.1.1.1")
                            .remoteAddress(InetSocketAddress("10.0.0.1", 0)),
                    )
                var passed = false
                val chain =
                    GatewayFilterChain {
                        passed = true
                        Mono.empty()
                    }
                filter.filter(ex, chain).awaitSingleOrNull()
                then("the IP resolves and the chain passes with RateLimit info stamped") {
                    passed shouldBe true
                    ex.response.headers.getFirst("X-RateLimit-Remaining") shouldNotBe null
                }
            }
        }

        given("SecurityFilter with a tight login rate limit") {
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = false,
                            enableRateLimit = true,
                            // Keep the generic dimensions loose so only the login counter can trip.
                            ipMaxRequests = 100000,
                            userMaxRequests = 100000,
                            endpointMaxRequests = 100000,
                            windowSeconds = 60,
                            loginMaxRequests = 10,
                            loginWindowSeconds = 60,
                            loginPaths = listOf("/v1/auth/login"),
                        ),
                )

            `when`("the 11th login attempt within the window arrives from the same IP") {
                val rateLimit = RateLimitService(InMemoryModule())
                val filter =
                    SecurityFilter(BlacklistService(InMemoryModule()), rateLimit, cfg, jsonMapper, resolver, metrics)

                fun loginRequest() =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .post("/v1/auth/login")
                            .remoteAddress(InetSocketAddress("7.7.7.7", 0)),
                    )

                repeat(10) { filter.filter(loginRequest(), GatewayFilterChain { Mono.empty() }).awaitSingleOrNull() }

                val ex = loginRequest()
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the 11th login is blocked with 429") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }

            `when`("further login attempts arrive percent-encoded or with path parameters") {
                val rateLimit = RateLimitService(InMemoryModule())
                val filter =
                    SecurityFilter(BlacklistService(InMemoryModule()), rateLimit, cfg, jsonMapper, resolver, metrics)

                // URI.create keeps the escapes as sent; the String overload would encode '%' again.
                fun loginRequest(path: String) =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .method(HttpMethod.POST, URI.create(path))
                            .remoteAddress(InetSocketAddress("7.7.7.8", 0)),
                    )

                repeat(
                    10,
                ) {
                    filter
                        .filter(
                            loginRequest("/v1/auth/login"),
                            GatewayFilterChain { Mono.empty() },
                        ).awaitSingleOrNull()
                }

                val variants = listOf("/v1/auth/%6Cogin", "/v1/auth/login;x=1", "/v1/%61uth/login")
                val statuses =
                    variants.map { path ->
                        val ex = loginRequest(path)
                        filter.filter(ex, GatewayFilterChain { Mono.empty() }).awaitSingleOrNull()
                        ex.response.statusCode
                    }
                then("they count as the same login path and are blocked with 429") {
                    statuses shouldBe List(variants.size) { HttpStatus.TOO_MANY_REQUESTS }
                }
            }

            `when`("one endpoint is requested under different encodings") {
                val filter =
                    SecurityFilter(
                        BlacklistService(InMemoryModule()),
                        RateLimitService(InMemoryModule()),
                        cfg.copy(security = cfg.security.copy(endpointMaxRequests = 1)),
                        jsonMapper,
                        resolver,
                        metrics,
                    )

                fun get(path: String): MockServerWebExchange {
                    val ex =
                        MockServerWebExchange.from(
                            MockServerHttpRequest
                                .method(HttpMethod.GET, URI.create(path))
                                .remoteAddress(InetSocketAddress("7.7.7.9", 0)),
                        )
                    return ex
                }

                filter.filter(get("/v1/posts/a"), GatewayFilterChain { Mono.empty() }).awaitSingleOrNull()
                val encoded = get("/v1/posts/%61")
                filter.filter(encoded, GatewayFilterChain { Mono.empty() }).awaitSingleOrNull()
                then("they share one endpoint counter") {
                    encoded.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }

            `when`("a non-login path is hit many times from the same IP") {
                val rateLimit = RateLimitService(InMemoryModule())
                val filter =
                    SecurityFilter(BlacklistService(InMemoryModule()), rateLimit, cfg, jsonMapper, resolver, metrics)

                fun postsRequest() =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("7.7.7.7", 0)),
                    )

                repeat(10) { filter.filter(postsRequest(), GatewayFilterChain { Mono.empty() }).awaitSingleOrNull() }

                val ex = postsRequest()
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("it is unaffected by the login counter and still passes") {
                    passed shouldBe true
                }
            }
        }

        given("SecurityFilter when the security check times out") {
            // A RedisModule whose `increment` parks forever — simulates a stalled Redis
            // call that never reaches `ReactiveRedissonClientModule`'s per-call dispatch
            // (which would otherwise have routed by `redisFailureMode` itself).
            class StallingRedisModule : RedisModule {
                override suspend fun set(key: String, value: String, ttlSeconds: Long?): Boolean = false

                override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean = true

                override suspend fun get(key: String): String? = null

                override suspend fun exists(key: String): Boolean = false

                override suspend fun delete(key: String): Boolean = false

                override suspend fun increment(key: String, count: Long, ttlSeconds: Long): Long {
                    // Long enough to outrun any reasonable timeoutMs in tests but cooperative
                    // (delay is cancellable, so withTimeout can interrupt it cleanly).
                    delay(10_000)
                    return 0L
                }

                override suspend fun remainingTtl(key: String): Long = -1L

                override suspend fun scanKeys(pattern: String, limit: Int): List<String> = emptyList()
            }

            fun filterFor(mode: RedisFailureMode): SecurityFilter {
                val cfg =
                    AppConfig(
                        security =
                            AppConfig.Security(
                                timeoutMs = 100,
                                enableBlacklist = false,
                                enableRateLimit = true,
                                redisFailureMode = mode,
                            ),
                    )
                return SecurityFilter(
                    BlacklistService(InMemoryModule()),
                    RateLimitService(StallingRedisModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    metrics,
                )
            }

            `when`("mode=FAIL_OPEN and Redis stalls past the deadline") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.6.1", 0)),
                    )
                var passed = false
                filterFor(RedisFailureMode.FAIL_OPEN)
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the chain still passes — availability preferred over correctness") {
                    passed shouldBe true
                }
            }

            `when`("mode=FAIL_CLOSED and Redis stalls past the deadline") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.6.2", 0)),
                    )
                var passed = false
                filterFor(RedisFailureMode.FAIL_CLOSED)
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then(
                    "the request is blocked with 429 — without this, FAIL_CLOSED would silently degrade to fail-open on slow Redis",
                ) {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }

            `when`("mode=HYBRID_IN_MEMORY and Redis stalls past the deadline") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.6.3", 0)),
                    )
                var passed = false
                filterFor(RedisFailureMode.HYBRID_IN_MEMORY)
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then(
                    "the chain passes — HYBRID's contract is 'throttle when Redis is unreachable', not 'deny on slow Redis'",
                ) {
                    passed shouldBe true
                }
            }
        }

        given("SecurityFilter when the blacklist lookup itself fails") {
            // Mirrors ReactiveRedissonClientModule.exists, which deliberately propagates
            // Redis failures instead of fabricating `false` — otherwise the blacklist
            // would silently turn off regardless of redisFailureMode.
            class ThrowingExistsModule : RedisModule {
                override suspend fun set(key: String, value: String, ttlSeconds: Long?): Boolean = false

                override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean = true

                override suspend fun get(key: String): String? = null

                override suspend fun exists(key: String): Boolean = error("redis down")

                override suspend fun delete(key: String): Boolean = false

                override suspend fun increment(key: String, count: Long, ttlSeconds: Long): Long = 0L

                override suspend fun remainingTtl(key: String): Long = -1L

                override suspend fun scanKeys(pattern: String, limit: Int): List<String> = emptyList()
            }

            fun filterFor(mode: RedisFailureMode): SecurityFilter {
                val cfg =
                    AppConfig(
                        security =
                            AppConfig.Security(
                                timeoutMs = 2000,
                                enableBlacklist = true,
                                enableRateLimit = false,
                                redisFailureMode = mode,
                            ),
                    )
                return SecurityFilter(
                    BlacklistService(ThrowingExistsModule()),
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    metrics,
                )
            }

            `when`("mode=FAIL_CLOSED and the blacklist check throws") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.7.1", 0)),
                    )
                var passed = false
                filterFor(RedisFailureMode.FAIL_CLOSED)
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the request is denied — the blacklist must not silently disable") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }

            `when`("mode=FAIL_OPEN and the blacklist check throws") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.7.2", 0)),
                    )
                var passed = false
                filterFor(RedisFailureMode.FAIL_OPEN)
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the chain passes — availability preferred, per the configured stance") {
                    passed shouldBe true
                }
            }
        }

        given("SecurityFilter when the downstream call is slow, fails or is cancelled") {
            // DefaultGatewayFilterChain.filter() wraps the rest of the chain in Mono.defer, so one
            // subscription here is one run of the remaining filters (NettyRoutingFilter included).
            class CountingChain(
                private val downstream: () -> Mono<Void>,
            ) : GatewayFilterChain {
                val runs = AtomicInteger()
                val completions = AtomicInteger()

                override fun filter(exchange: ServerWebExchange): Mono<Void> =
                    Mono.defer {
                        runs.incrementAndGet()
                        downstream().doOnSuccess { completions.incrementAndGet() }
                    }
            }

            fun filterFor(mode: RedisFailureMode) =
                SecurityFilter(
                    BlacklistService(InMemoryModule()),
                    RateLimitService(InMemoryModule()),
                    // Generous margin: the in-memory checks must finish well inside it even on a slow CI
                    // runner, while the backend below (1000 ms) is still slower than the deadline.
                    AppConfig(security = AppConfig.Security(timeoutMs = 500, redisFailureMode = mode)),
                    jsonMapper,
                    resolver,
                    metrics,
                )

            fun upload(ip: String) =
                MockServerWebExchange.from(
                    MockServerHttpRequest
                        .post("/v1/files/upload/a")
                        .remoteAddress(InetSocketAddress(ip, 0)),
                )

            `when`("the backend answers after timeoutMs (mode=HYBRID_IN_MEMORY)") {
                val chain = CountingChain { Mono.delay(Duration.ofMillis(1000)).then() }
                filterFor(RedisFailureMode.HYBRID_IN_MEMORY).filter(upload("6.6.8.1"), chain).awaitSingleOrNull()
                then("the downstream call runs once, to completion — timeoutMs bounds only the checks") {
                    chain.runs.get() shouldBe 1
                    chain.completions.get() shouldBe 1
                }
            }

            `when`("the backend answers after timeoutMs (mode=FAIL_CLOSED)") {
                val chain = CountingChain { Mono.delay(Duration.ofMillis(1000)).then() }
                val ex = upload("6.6.8.2")
                filterFor(RedisFailureMode.FAIL_CLOSED).filter(ex, chain).awaitSingleOrNull()
                then("a slow but healthy backend is not turned into a 429") {
                    chain.runs.get() shouldBe 1
                    chain.completions.get() shouldBe 1
                    ex.response.statusCode shouldBe null
                }
            }

            `when`("the downstream call fails") {
                val chain = CountingChain { Mono.error(IllegalStateException("connection refused")) }
                val error =
                    shouldThrow<IllegalStateException> {
                        filterFor(RedisFailureMode.HYBRID_IN_MEMORY)
                            .filter(upload("6.6.8.3"), chain)
                            .awaitSingleOrNull()
                    }
                then("the error reaches the caller and the chain is not run again") {
                    error.message shouldBe "connection refused"
                    chain.runs.get() shouldBe 1
                }
            }

            `when`("the exchange is cancelled while the backend is in flight") {
                val chain = CountingChain { Mono.never() }
                val subscription =
                    filterFor(RedisFailureMode.HYBRID_IN_MEMORY)
                        .filter(upload("6.6.8.4"), chain)
                        .subscribe()
                eventually(2.seconds) { chain.runs.get() shouldBe 1 }
                subscription.dispose()
                delay(300)
                then("the cancellation is not treated as a failed check that re-runs the chain") {
                    chain.runs.get() shouldBe 1
                }
            }

            `when`("the exchange is cancelled while the checks are still running") {
                // A Redis call that never answers: the client goes away before the deadline.
                class StallingModule : RedisModule by InMemoryModule() {
                    val entered = AtomicBoolean()

                    override suspend fun increment(key: String, count: Long, ttlSeconds: Long): Long {
                        entered.set(true)
                        awaitCancellation()
                    }
                }
                val stalling = StallingModule()
                val chain = CountingChain { Mono.empty() }
                val subscription =
                    SecurityFilter(
                        BlacklistService(InMemoryModule()),
                        RateLimitService(stalling),
                        AppConfig(
                            security =
                                AppConfig.Security(
                                    timeoutMs = 5000,
                                    redisFailureMode = RedisFailureMode.HYBRID_IN_MEMORY,
                                ),
                        ),
                        jsonMapper,
                        resolver,
                        metrics,
                    ).filter(upload("6.6.8.5"), chain).subscribe()
                eventually(2.seconds) { stalling.entered.get() shouldBe true }
                subscription.dispose()
                delay(300)
                then("the cancellation is rethrown, not handled as a failed check that lets the request through") {
                    chain.runs.get() shouldBe 0
                }
            }
        }

        given("SecurityFilter when a check fails with a CancellationException while the request is live") {
            // A library can surface an internally cancelled future as a CancellationException error.
            // The exchange is not cancelled, so this is an ordinary check failure.
            class CancellingExistsModule : RedisModule by InMemoryModule() {
                override suspend fun exists(key: String): Boolean =
                    throw CancellationException("cancelled inside the client")
            }

            `when`("mode=FAIL_CLOSED") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.9.1", 0)),
                    )
                var passed = false
                SecurityFilter(
                    BlacklistService(CancellingExistsModule()),
                    RateLimitService(InMemoryModule()),
                    AppConfig(security = AppConfig.Security(redisFailureMode = RedisFailureMode.FAIL_CLOSED)),
                    jsonMapper,
                    resolver,
                    metrics,
                ).filter(
                    ex,
                    GatewayFilterChain {
                        passed = true
                        Mono.empty()
                    },
                ).awaitSingleOrNull()
                then("it follows redisFailureMode (429) instead of failing the request") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }
        }

        given("SecurityFilter with all checks disabled") {
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            enableBlacklist = false,
                            enableRateLimit = false,
                        ),
                )
            val filter =
                SecurityFilter(
                    BlacklistService(InMemoryModule()),
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    metrics,
                )

            `when`("any request arrives") {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("6.6.6.4", 0)),
                    )
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the chain passes through") {
                    passed shouldBe true
                }
            }

            `when`("a request arrives with no resolvable peer address") {
                // Even with every check disabled the filter refuses an address-less
                // request: a null remoteAddress would otherwise collapse all such
                // requests into one shared rate-limit identity ("unknown").
                val ex = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/posts"))
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the request is refused with 403 ACCESS_DENIED") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.FORBIDDEN
                    val body = ex.response.bodyAsString.awaitSingleOrNull() ?: ""
                    body shouldContain "ACCESS_DENIED"
                }
            }
        }
        given("SecurityFilter with the per-API-key dimension configured") {
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = false,
                            enableRateLimit = true,
                            // Generous so only the API-key dimension can trip.
                            ipMaxRequests = 1000,
                            userMaxRequests = 1000,
                            endpointMaxRequests = 1000,
                            windowSeconds = 60,
                            apiKeyMaxRequests = 2,
                            allowedApiKeys = listOf("known-key"),
                        ),
                )

            fun requestWith(apiKey: String?, ip: String): MockServerWebExchange {
                val builder = MockServerHttpRequest.get("/v1/posts").remoteAddress(InetSocketAddress(ip, 0))
                val ex = MockServerWebExchange.from(builder)
                // Stand in for TrustHeaderStripFilter(-200), which captures the inbound header
                // into this attribute and then removes it.
                apiKey?.let { ex.attributes[TrustHeaderStripFilter.CAPTURED_API_KEY_ATTR] = it }
                return ex
            }

            `when`("a recognised API key exceeds its own limit") {
                val blacklist = BlacklistService(InMemoryModule())
                val rateLimit = RateLimitService(InMemoryModule())
                val filter = SecurityFilter(blacklist, rateLimit, cfg, jsonMapper, resolver, metrics)
                repeat(2) {
                    filter
                        .filter(requestWith("known-key", "1.1.1.1"), GatewayFilterChain { Mono.empty() })
                        .awaitSingleOrNull()
                }
                val ex = requestWith("known-key", "1.1.1.1")
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the third request is blocked with 429 even though every other limit is far away") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }

            `when`("an unrecognised API key is supplied repeatedly") {
                val blacklist = BlacklistService(InMemoryModule())
                val rateLimit = RateLimitService(InMemoryModule())
                val filter = SecurityFilter(blacklist, rateLimit, cfg, jsonMapper, resolver, metrics)
                // A client rotating random keys must NOT earn a fresh bucket each time; these
                // requests are simply not counted in the API-key dimension at all.
                repeat(5) { i ->
                    filter
                        .filter(requestWith("random-$i", "2.2.2.2"), GatewayFilterChain { Mono.empty() })
                        .awaitSingleOrNull()
                }
                val ex = requestWith("random-99", "2.2.2.2")
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the request still passes — unknown keys never get a counter") {
                    passed shouldBe true
                }
            }

            `when`("a recognised key is used from a second IP") {
                val blacklist = BlacklistService(InMemoryModule())
                val rateLimit = RateLimitService(InMemoryModule())
                val filter = SecurityFilter(blacklist, rateLimit, cfg, jsonMapper, resolver, metrics)
                repeat(2) {
                    filter
                        .filter(requestWith("known-key", "3.3.3.3"), GatewayFilterChain { Mono.empty() })
                        .awaitSingleOrNull()
                }
                val ex = requestWith("known-key", "4.4.4.4")
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the counter follows the key, not the IP, so it is still blocked") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.TOO_MANY_REQUESTS
                }
            }
        }

        given("SecurityFilter with allowedApiKeys left empty (the default)") {
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = false,
                            enableRateLimit = true,
                            ipMaxRequests = 1000,
                            userMaxRequests = 1000,
                            endpointMaxRequests = 1000,
                            windowSeconds = 60,
                            apiKeyMaxRequests = 1,
                        ),
                )
            val filter =
                SecurityFilter(
                    BlacklistService(InMemoryModule()),
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    metrics,
                )

            fun keyedRequest(apiKey: String): MockServerWebExchange {
                val request =
                    MockServerHttpRequest
                        .get("/v1/posts")
                        .remoteAddress(InetSocketAddress("6.6.6.6", 0))
                val exchange = MockServerWebExchange.from(request)
                exchange.attributes[TrustHeaderStripFilter.CAPTURED_API_KEY_ATTR] = apiKey
                return exchange
            }

            `when`("requests arrive carrying an API key") {
                repeat(3) {
                    filter
                        .filter(keyedRequest("any-key"), GatewayFilterChain { Mono.empty() })
                        .awaitSingleOrNull()
                }
                val ex = keyedRequest("any-key")
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("the dimension is inert and nothing is throttled by it") {
                    passed shouldBe true
                }
            }
        }
        given("a healthy Redis but a downstream slower than security.timeoutMs") {
            // Regression: chain.filter used to run *inside* withTimeout(timeoutMs), so any
            // downstream slower than the budget was reported as a Redis timeout and then
            // forwarded a SECOND time by the failure handler. Non-idempotent traffic (login
            // POSTs, uploads) was therefore executed twice on the backend, and the
            // FILE-UPLOAD route — response-timeout 300s — could never complete normally.
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 200,
                            enableBlacklist = true,
                            enableRateLimit = true,
                        ),
                )
            val filter =
                SecurityFilter(
                    BlacklistService(InMemoryModule()),
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    metrics,
                )

            `when`("the downstream takes 3x the security timeout") {
                val invocations = AtomicInteger(0)
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/files/upload/x")
                            .remoteAddress(InetSocketAddress("7.7.7.7", 0)),
                    )
                val chain =
                    GatewayFilterChain {
                        mono {
                            invocations.incrementAndGet()
                            delay(600)
                            null
                        }.then()
                    }
                filter.filter(ex, chain).awaitSingleOrNull()

                then("the downstream is invoked exactly once") {
                    invocations.get() shouldBe 1
                }

                then("the request is not blocked — the security check itself never timed out") {
                    ex.response.statusCode shouldNotBe HttpStatus.TOO_MANY_REQUESTS
                    ex.response.statusCode shouldNotBe HttpStatus.FORBIDDEN
                }
            }
        }

        given("SecurityFilter recording metrics") {
            val registry = SimpleMeterRegistry()
            val localMetrics = SecurityMetrics(registry)
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = true,
                            enableRateLimit = false,
                        ),
                )
            val blacklist = BlacklistService(InMemoryModule())
            val filter =
                SecurityFilter(
                    blacklist,
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    localMetrics,
                )

            `when`("a blacklisted request is refused") {
                blacklist.addIpToBlacklist("11.11.11.11")
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("11.11.11.11", 0)),
                    )
                filter.filter(ex, GatewayFilterChain { Mono.empty() }).awaitSingleOrNull()

                then("a block counter is emitted with the audit reason as its tag") {
                    registry
                        .counter(SecurityMetrics.BLOCKS, "reason", "BLACKLISTED")
                        .count() shouldBe 1.0
                }

                then("the check duration is timed") {
                    registry
                        .find(SecurityMetrics.CHECK_DURATION)
                        .timers()
                        .sumOf { it.count() } shouldBe 1L
                    registry
                        .find(SecurityMetrics.CHECK_DURATION)
                        .tag("outcome", "blocked")
                        .timer()
                        ?.count() shouldBe 1L
                }
            }

            `when`("the duration histogram is scraped by Prometheus") {
                val prometheus = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
                val scrapedBlacklist = BlacklistService(InMemoryModule())
                scrapedBlacklist.addIpToBlacklist("11.11.11.13")
                SecurityFilter(
                    scrapedBlacklist,
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    SecurityMetrics(prometheus),
                ).filter(
                    MockServerWebExchange.from(
                        MockServerHttpRequest.get("/v1/posts").remoteAddress(InetSocketAddress("11.11.11.13", 0)),
                    ),
                    GatewayFilterChain { Mono.empty() },
                ).awaitSingleOrNull()
                val buckets =
                    Regex("""gateway_security_check_duration_seconds_bucket\{[^}]*le="([0-9.E+-]+)"""")
                        .findAll(prometheus.scrape())
                        .map { it.groupValues[1].toDouble() }
                        .toList()
                then("its buckets stop at 5 s instead of Micrometer's default 30 s") {
                    buckets.isNotEmpty() shouldBe true
                    buckets.max() shouldBe 5.0
                }
            }

            `when`("the check itself fails under FAIL_CLOSED") {
                val failingRegistry = SimpleMeterRegistry()
                val failing =
                    object : RedisModule by InMemoryModule() {
                        override suspend fun exists(key: String): Boolean = error("redis down")
                    }
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("11.11.11.12", 0)),
                    )
                SecurityFilter(
                    BlacklistService(failing),
                    RateLimitService(InMemoryModule()),
                    cfg.copy(security = cfg.security.copy(redisFailureMode = RedisFailureMode.FAIL_CLOSED)),
                    jsonMapper,
                    resolver,
                    SecurityMetrics(failingRegistry),
                ).filter(ex, GatewayFilterChain { Mono.empty() }).awaitSingleOrNull()

                then("the failure is counted with its kind, stance and outcome, and timed once as an exception") {
                    failingRegistry
                        .counter(
                            SecurityMetrics.CHECK_FAILURES,
                            "kind",
                            "exception",
                            "failureMode",
                            "FAIL_CLOSED",
                            "outcome",
                            "denied",
                        ).count() shouldBe 1.0
                    failingRegistry
                        .find(SecurityMetrics.CHECK_DURATION)
                        .timers()
                        .associate { it.id.getTag("outcome") to it.count() } shouldBe mapOf("exception" to 1L)
                }
            }
        }

        given("SecurityFilter whose metrics registry throws") {
            // A metrics fault must neither fail the request nor change the decision.
            val throwingRegistry =
                SimpleMeterRegistry().apply {
                    config().meterFilter(
                        object : MeterFilter {
                            override fun map(id: Meter.Id): Meter.Id =
                                if (id.name.startsWith("gateway.security")) error("metrics backend down") else id
                        },
                    )
                }
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = true,
                            enableRateLimit = false,
                            redisFailureMode = RedisFailureMode.FAIL_OPEN,
                        ),
                )

            fun exchangeFrom(ip: String) =
                MockServerWebExchange.from(
                    MockServerHttpRequest.get("/v1/posts").remoteAddress(InetSocketAddress(ip, 0)),
                )

            `when`("a blacklisted IP is checked under FAIL_OPEN") {
                val blacklist = BlacklistService(InMemoryModule())
                blacklist.addIpToBlacklist("12.12.12.12")
                val forwarded = AtomicInteger()
                val ex = exchangeFrom("12.12.12.12")
                SecurityFilter(
                    blacklist,
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    SecurityMetrics(throwingRegistry),
                ).filter(
                    ex,
                    GatewayFilterChain {
                        Mono.defer {
                            forwarded.incrementAndGet()
                            Mono.empty()
                        }
                    },
                ).awaitSingleOrNull()
                then("it is still refused and never forwarded") {
                    ex.response.statusCode shouldBe HttpStatus.FORBIDDEN
                    forwarded.get() shouldBe 0
                }
            }

            `when`("the blacklist lookup fails under FAIL_OPEN") {
                val failing =
                    object : RedisModule by InMemoryModule() {
                        override suspend fun exists(key: String): Boolean = error("redis down")
                    }
                val forwarded = AtomicInteger()
                SecurityFilter(
                    BlacklistService(failing),
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    SecurityMetrics(throwingRegistry),
                ).filter(
                    exchangeFrom("12.12.12.13"),
                    GatewayFilterChain {
                        Mono.defer {
                            forwarded.incrementAndGet()
                            Mono.empty()
                        }
                    },
                ).awaitSingleOrNull()
                then("it is forwarded once, as FAIL_OPEN decides, though no failure counter could be written") {
                    forwarded.get() shouldBe 1
                }
            }
        }

        given("a blacklisted API key") {
            // Regression: the admin endpoint can store API_KEY entries, but isAnyBlacklisted
            // only looked at IP and user, so such an entry was silently unenforced.
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 2000,
                            enableBlacklist = true,
                            enableRateLimit = false,
                            allowedApiKeys = listOf("known-key"),
                        ),
                )
            val blacklist = BlacklistService(InMemoryModule())
            val filter =
                SecurityFilter(
                    blacklist,
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    metrics,
                )

            fun request(apiKey: String?): MockServerWebExchange {
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("20.20.20.20", 0)),
                    )
                apiKey?.let { ex.attributes[TrustHeaderStripFilter.CAPTURED_API_KEY_ATTR] = it }
                return ex
            }

            `when`("a request presents the blacklisted key") {
                blacklist.addApiKeyToBlacklist("known-key", "leaked")
                val ex = request("known-key")
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("it is blocked, not merely throttled") {
                    passed shouldBe false
                    ex.response.statusCode shouldBe HttpStatus.FORBIDDEN
                }
            }

            `when`("a request presents no API key from the same IP") {
                blacklist.addApiKeyToBlacklist("known-key", "leaked")
                val ex = request(null)
                var passed = false
                filter
                    .filter(
                        ex,
                        GatewayFilterChain {
                            passed = true
                            Mono.empty()
                        },
                    ).awaitSingleOrNull()
                then("it passes — the block follows the key, not the IP") {
                    passed shouldBe true
                }
            }
        }

        given("a client that cancels while the security check is running") {
            // Regression: CancellationException extends Exception, so the generic catch used to
            // swallow client cancellation, count it as a check failure, and still forward
            // downstream under FAIL_OPEN / HYBRID.
            val checkStarted = AtomicBoolean(false)
            val stalling =
                object : RedisModule {
                    override suspend fun set(key: String, value: String, ttlSeconds: Long?) = true

                    override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean = true

                    override suspend fun get(key: String): String? = null

                    override suspend fun exists(key: String): Boolean {
                        checkStarted.set(true)
                        delay(10_000)
                        return false
                    }

                    override suspend fun delete(key: String) = true

                    override suspend fun increment(key: String, count: Long, ttlSeconds: Long) = 1L

                    override suspend fun remainingTtl(key: String): Long = -1

                    override suspend fun scanKeys(pattern: String, limit: Int): List<String> = emptyList()
                }
            val registry = SimpleMeterRegistry()
            val cfg =
                AppConfig(
                    security =
                        AppConfig.Security(
                            timeoutMs = 30_000,
                            enableBlacklist = true,
                            enableRateLimit = false,
                            redisFailureMode = RedisFailureMode.FAIL_OPEN,
                        ),
                )
            val filter =
                SecurityFilter(
                    BlacklistService(stalling),
                    RateLimitService(InMemoryModule()),
                    cfg,
                    jsonMapper,
                    resolver,
                    SecurityMetrics(registry),
                )

            `when`("the subscription is cancelled before the check completes") {
                val passed = AtomicBoolean(false)
                val ex =
                    MockServerWebExchange.from(
                        MockServerHttpRequest
                            .get("/v1/posts")
                            .remoteAddress(InetSocketAddress("21.21.21.21", 0)),
                    )
                val disposable =
                    filter
                        .filter(
                            ex,
                            GatewayFilterChain {
                                passed.set(true)
                                Mono.empty()
                            },
                        ).subscribe()
                eventually(5.seconds) { checkStarted.get() shouldBe true }
                disposable.dispose()
                eventually(5.seconds) {
                    registry
                        .find(SecurityMetrics.CHECK_DURATION)
                        .tag("outcome", "cancelled")
                        .timer()
                        ?.count() shouldBe 1L
                }

                then("the downstream is never invoked for an abandoned request") {
                    passed.get() shouldBe false
                }

                then("the check duration is recorded once, as cancelled") {
                    registry
                        .find(SecurityMetrics.CHECK_DURATION)
                        .timers()
                        .associate { it.id.getTag("outcome") to it.count() } shouldBe mapOf("cancelled" to 1L)
                }

                then("cancellation is not recorded as a security-check failure") {
                    registry
                        .find(SecurityMetrics.CHECK_FAILURES)
                        .counters()
                        .sumOf { it.count() } shouldBe 0.0
                }
            }
        }
    })
