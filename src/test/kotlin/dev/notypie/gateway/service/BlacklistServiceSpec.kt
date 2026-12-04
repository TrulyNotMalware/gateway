package dev.notypie.gateway.service

import dev.notypie.gateway.modules.redis.InMemoryModule
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe

class BlacklistServiceSpec :
    BehaviorSpec({

        given("BlacklistService backed by InMemoryModule") {
            `when`("an API key is blacklisted") {
                val module = InMemoryModule()
                val svc = BlacklistService(module)
                svc.add(BlacklistType.API_KEY, "sk-live-plaintext", "leaked")
                then("Redis holds its SHA-256 digest; lookups and listings still work from the key") {
                    module.scanKeys("blacklist:api_key*", 10) shouldBe
                        listOf("blacklist:api_key_sha256:${apiKeyDigest("sk-live-plaintext")}")
                    apiKeyDigest("abc") shouldBe "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                    svc.isBlacklisted(BlacklistType.API_KEY, "sk-live-plaintext") shouldBe true
                    svc.list(BlacklistType.API_KEY, 10).single().value shouldBe
                        "sha256:${apiKeyDigest("sk-live-plaintext")}"
                    svc.find(BlacklistType.API_KEY, "sk-live-plaintext")?.reason shouldBe "leaked"
                    svc.remove(BlacklistType.API_KEY, "sk-live-plaintext") shouldBe true
                }
            }

            `when`("an API-key entry was written with the plaintext key before keys were hashed") {
                val module = InMemoryModule()
                // A plaintext key that happens to look like a digest must not be listed as one.
                val legacyKey = "a".repeat(64)
                module.set("blacklist:api_key:$legacyKey", "old", null)
                val svc = BlacklistService(module)
                then("it is neither listed nor matched, so the key is never printed") {
                    svc.list(BlacklistType.API_KEY, 10) shouldBe emptyList()
                    svc.isBlacklisted(BlacklistType.API_KEY, legacyKey) shouldBe false
                }
            }

            `when`("addIfAbsent meets an existing entry") {
                val svc = BlacklistService(InMemoryModule())
                val first = svc.addIfAbsent(BlacklistType.USER, "mallory", "first")
                val second = svc.addIfAbsent(BlacklistType.USER, "mallory", "second", ttlSeconds = 60)
                then("the existing entry is kept, and find reports it; a missing value finds nothing") {
                    first shouldBe true
                    second shouldBe false
                    svc.find(BlacklistType.USER, "mallory") shouldBe BlacklistService.Entry("mallory", "first", -1)
                    svc.find(BlacklistType.USER, "nobody") shouldBe null
                }
            }

            `when`("an IP is added to the blacklist") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("1.2.3.4")
                then("isBlacklisted returns true") {
                    svc.isBlacklisted(BlacklistType.IP, "1.2.3.4") shouldBe true
                    svc.isBlacklisted(BlacklistType.IP, "9.9.9.9") shouldBe false
                }
            }

            `when`("a user and an API key are blacklisted") {
                val svc = BlacklistService(InMemoryModule())
                svc.addUserToBlacklist("alice", "abuse")
                svc.addApiKeyToBlacklist("key-xyz", "leak")
                then("each type matches exactly") {
                    svc.isBlacklisted(BlacklistType.USER, "alice") shouldBe true
                    svc.isBlacklisted(BlacklistType.API_KEY, "key-xyz") shouldBe true
                    svc.isBlacklisted(BlacklistType.USER, "bob") shouldBe false
                }
            }

            `when`("isAnyBlacklisted is called with IP and user together") {
                val svc = BlacklistService(InMemoryModule())
                svc.addUserToBlacklist("alice", "abuse")
                then("returns true if any of them matches") {
                    svc.isAnyBlacklisted("1.2.3.4", "alice") shouldBe true
                    svc.isAnyBlacklisted("1.2.3.4", "bob") shouldBe false
                }
            }

            `when`("an entry is removed") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("1.2.3.4")
                val removed = svc.remove(BlacklistType.IP, "1.2.3.4")
                val removedAgain = svc.remove(BlacklistType.IP, "1.2.3.4")
                then("the first removal reports true and the entry is gone") {
                    removed shouldBe true
                    removedAgain shouldBe false
                    svc.isBlacklisted(BlacklistType.IP, "1.2.3.4") shouldBe false
                }
            }

            `when`("entries are listed by type") {
                val svc = BlacklistService(InMemoryModule())
                svc.add(BlacklistType.IP, "1.1.1.1", "scanner")
                svc.add(BlacklistType.IP, "2.2.2.2", "scanner")
                svc.add(BlacklistType.USER, "mallory", "abuse")
                val ips = svc.list(BlacklistType.IP, 100)
                val users = svc.list(BlacklistType.USER, 100)
                then("only that type is returned, with the key prefix stripped") {
                    ips.map { it.value }.sorted() shouldBe listOf("1.1.1.1", "2.2.2.2")
                    users.map { it.value } shouldBe listOf("mallory")
                }
                then("the stored reason comes back with each entry") {
                    users.single().reason shouldBe "abuse"
                }
                then("a no-TTL entry reports -1, matching Redis conventions") {
                    users.single().ttlSeconds shouldBe -1L
                }
            }

            `when`("an entry is written with a TTL") {
                val svc = BlacklistService(InMemoryModule())
                svc.add(BlacklistType.IP, "3.3.3.3", "auto", ttlSeconds = 60)
                then("the listing reports the remaining TTL") {
                    svc.list(BlacklistType.IP, 100).single().ttlSeconds shouldBeGreaterThan 0L
                }
            }

            `when`("the listing limit is smaller than the number of entries") {
                val svc = BlacklistService(InMemoryModule())
                repeat(10) { svc.add(BlacklistType.IP, "10.0.0.$it", "bulk") }
                then("the result is capped so an admin call cannot walk an unbounded keyspace") {
                    svc.list(BlacklistType.IP, 3).size shouldBe 3
                }
            }

            `when`("a listing limit above MAX_LIST_LIMIT is requested") {
                val svc = BlacklistService(InMemoryModule())
                svc.add(BlacklistType.IP, "4.4.4.4", "x")
                then("it is clamped rather than rejected") {
                    svc.list(BlacklistType.IP, Int.MAX_VALUE).size shouldBe 1
                }
            }

            `when`("all identifiers are null") {
                val svc = BlacklistService(InMemoryModule())
                then("returns false (nothing to check)") {
                    svc.isAnyBlacklisted("", null) shouldBe false
                }
            }
        }

        given("a write with a non-positive TTL") {
            `when`("ttlSeconds is 0 or negative") {
                then("it is refused — Redis would reject it and the in-memory store would keep it forever") {
                    listOf(0L, -1L).forEach { ttl ->
                        shouldThrow<IllegalArgumentException> {
                            BlacklistService(InMemoryModule()).add(BlacklistType.IP, "1.2.3.4", "manual", ttl)
                        }
                    }
                }
            }
        }
    })
