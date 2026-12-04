package dev.notypie.gateway.service

import dev.notypie.gateway.modules.redis.InMemoryModule
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe

class RateLimitServiceSpec :
    BehaviorSpec({

        given("RateLimitService backed by InMemoryModule") {
            `when`("requests stay within the limit") {
                val svc = RateLimitService(InMemoryModule())
                val result = svc.checkIpRateLimit("1.2.3.4", maxRequests = 5, windowSeconds = 60)
                then("allowed=true and the remaining counter is non-negative") {
                    result.allowed shouldBe true
                    result.remaining shouldBeGreaterThanOrEqual 0L
                }
            }

            `when`("checkApiKeyRateLimit is used") {
                val svc = RateLimitService(InMemoryModule())
                repeat(3) { svc.checkApiKeyRateLimit("k-1", maxRequests = 3, windowSeconds = 60) }
                val over = svc.checkApiKeyRateLimit("k-1", maxRequests = 3, windowSeconds = 60)
                val otherKey = svc.checkApiKeyRateLimit("k-2", maxRequests = 3, windowSeconds = 60)
                val sameValueAsIp = svc.checkIpRateLimit("k-1", maxRequests = 3, windowSeconds = 60)
                then("the key has its own counter, isolated per key and from the IP namespace") {
                    over.allowed shouldBe false
                    otherKey.allowed shouldBe true
                    sameValueAsIp.allowed shouldBe true
                }
            }

            `when`("an API key is counted") {
                val module = InMemoryModule()
                RateLimitService(module).checkApiKeyRateLimit("sk-live-plaintext", maxRequests = 5, windowSeconds = 60)
                then("the Redis key carries its digest, never the key itself") {
                    module.scanKeys("rate_limit:api_key:*", 10) shouldBe
                        listOf("rate_limit:api_key:${apiKeyDigest("sk-live-plaintext")}")
                }
            }

            `when`("the same key is hit beyond its limit") {
                val svc = RateLimitService(InMemoryModule())
                repeat(5) { svc.checkIpRateLimit("1.2.3.4", maxRequests = 5, windowSeconds = 60) }
                val over = svc.checkIpRateLimit("1.2.3.4", maxRequests = 5, windowSeconds = 60)
                then("allowed=false is returned") {
                    over.allowed shouldBe false
                }
            }

            `when`("checkMultipleRateLimits compares counters") {
                val mod = InMemoryModule()
                val svc = RateLimitService(mod)
                // Prime the user counter to 1; with user limit=2, remaining=1 should be the smallest.
                svc.checkUserRateLimit("alice", maxRequests = 2, windowSeconds = 60)
                val result =
                    svc.checkMultipleRateLimits(
                        ip = "1.2.3.4",
                        userId = "alice",
                        endpoint = null,
                        limits =
                            RateLimitConfig(
                                ipMaxRequests = 1000,
                                userMaxRequests = 2,
                                windowSeconds = 60,
                            ),
                    )
                then("the tighter user counter dominates the remaining result") {
                    result.allowed shouldBe true
                    // user is now at 2 calls; limit=2 → remaining=0.
                    result.remaining shouldBe 0L
                }
            }

            `when`("one dimension is exactly at its limit while another is already over") {
                val svc = RateLimitService(InMemoryModule())
                val limits =
                    RateLimitConfig(
                        ipMaxRequests = 2,
                        userMaxRequests = 1000,
                        endpointMaxRequests = 1,
                        windowSeconds = 60,
                    )
                // 1st request: ip=1/2, endpoint=1/1 — both allowed.
                svc.checkMultipleRateLimits(ip = "5.6.7.8", userId = null, endpoint = "/e", limits = limits)
                // 2nd request: ip=2/2 (allowed, remaining 0), endpoint=2/1 (exceeded, remaining 0).
                val second =
                    svc.checkMultipleRateLimits(
                        ip = "5.6.7.8",
                        userId = null,
                        endpoint = "/e",
                        limits = limits,
                    )
                then("the exceeded dimension wins the tie at remaining=0") {
                    second.allowed shouldBe false
                }
            }

            `when`("all identifiers are null") {
                val svc = RateLimitService(InMemoryModule())
                val result = svc.checkMultipleRateLimits(null, null, null)
                then("the default allowed result is returned") {
                    result.allowed shouldBe true
                }
            }
        }
    })
