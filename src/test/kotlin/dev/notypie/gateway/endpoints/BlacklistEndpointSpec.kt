package dev.notypie.gateway.endpoints

import dev.notypie.gateway.configurations.AppConfig
import dev.notypie.gateway.modules.redis.InMemoryModule
import dev.notypie.gateway.modules.redis.RedisModule
import dev.notypie.gateway.service.BlacklistService
import dev.notypie.gateway.service.BlacklistType
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.reactor.awaitSingle
import kotlin.coroutines.cancellation.CancellationException

class BlacklistEndpointSpec :
    BehaviorSpec({

        fun endpointWith(service: BlacklistService, listLimit: Int = 100) =
            BlacklistEndpoint(
                service,
                AppConfig(blacklist = AppConfig.Blacklist(adminEnabled = true, adminListLimit = listLimit)),
            )

        given("the blacklist admin endpoint") {
            `when`("an IP is added through the endpoint") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val result =
                    endpoint.add(type = "ip", value = "1.2.3.4", reason = "scanner", ttlSeconds = null).awaitSingle()
                then("the write reaches the service — the whole point of the endpoint") {
                    result["added"] shouldBe true
                    svc.isBlacklisted(BlacklistType.IP, "1.2.3.4") shouldBe true
                }
                then("the type is normalised to its canonical name") {
                    result["type"] shouldBe "IP"
                }
            }

            `when`("no reason is supplied") {
                val svc = BlacklistService(InMemoryModule())
                val result =
                    endpointWith(
                        svc,
                    ).add(type = "USER", value = "mallory", reason = null, ttlSeconds = 60).awaitSingle()
                then("it defaults to 'manual' rather than storing an empty value") {
                    result["reason"] shouldBe "manual"
                    svc.list(BlacklistType.USER, 10).single().reason shouldBe "manual"
                }
            }

            `when`("a blank value is submitted") {
                val svc = BlacklistService(InMemoryModule())
                val result =
                    endpointWith(
                        svc,
                    ).add(type = "IP", value = "   ", reason = null, ttlSeconds = null).awaitSingle()
                then("it is rejected and nothing is written") {
                    result["error"] shouldBe "value must not be blank"
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("a value or reason is made only of invisible characters") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val zeroWidth =
                    endpoint.add(type = "USER", value = "\u200B", reason = null, ttlSeconds = null).awaitSingle()
                val invisibleReason =
                    endpoint
                        .add(
                            type = "USER",
                            value = "mallory",
                            reason = "\u200B\u200B",
                            ttlSeconds = null,
                        ).awaitSingle()
                then("the value is refused like a blank one and nothing is stored for it") {
                    zeroWidth["error"] shouldBe "value must not be blank"
                }
                then("the reason falls back to 'manual' instead of rendering as nothing") {
                    invisibleReason["reason"] shouldBe "manual"
                }
            }

            `when`("values sit exactly on the accepted bounds") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val oneSecond =
                    endpoint.add(type = "IP", value = "1.2.3.4", reason = null, ttlSeconds = 1).awaitSingle()
                val maxValue =
                    endpoint
                        .add(
                            type = "USER",
                            value = "u".repeat(BlacklistEndpoint.MAX_VALUE_LENGTH),
                            reason = "r".repeat(BlacklistEndpoint.MAX_REASON_LENGTH),
                            ttlSeconds = null,
                        ).awaitSingle()
                then("they are accepted") {
                    oneSecond["added"] shouldBe true
                    maxValue["added"] shouldBe true
                }
            }

            `when`("an entry that does not exist is removed, or a non-IP is checked as an IP") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val removed = endpoint.remove(path = arrayOf("USER", "nobody")).awaitSingle()
                val checked = endpoint.check(path = arrayOf("IP", "example.com")).awaitSingle()
                then("remove answers false and check reports the type error") {
                    removed["removed"] shouldBe false
                    checked["error"] shouldBe "'example.com' is not an IP address literal"
                }
            }

            `when`("an unknown type is used") {
                val svc = BlacklistService(InMemoryModule())
                val result = endpointWith(svc).check(path = arrayOf("banana", "x")).awaitSingle()
                then("the supported types are reported back instead of a 500") {
                    result["error"] shouldBe "unknown blacklist type 'banana'"
                    result["supported"] shouldBe listOf("IP", "USER", "API_KEY")
                }
            }

            `when`("a check or delete names a type but no value") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("5.5.5.5")
                val checked = endpointWith(svc).check(path = arrayOf("IP")).awaitSingle()
                val removed = endpointWith(svc).remove(path = arrayOf("IP")).awaitSingle()
                then("an error is returned and nothing is removed") {
                    checked["error"] shouldBe "expected /{type}/{value}"
                    removed["error"] shouldBe "expected /{type}/{value}"
                    svc.isBlacklisted(BlacklistType.IP, "5.5.5.5") shouldBe true
                }
            }

            `when`("an entry is checked and then removed") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                svc.addIpToBlacklist("5.5.5.5")
                val before = endpoint.check(path = arrayOf("IP", "5.5.5.5")).awaitSingle()
                val removal = endpoint.remove(path = arrayOf("IP", "5.5.5.5")).awaitSingle()
                val after = endpoint.check(path = arrayOf("IP", "5.5.5.5")).awaitSingle()
                then("the check reflects the state on both sides of the removal") {
                    before["blacklisted"] shouldBe true
                    removal["removed"] shouldBe true
                    after["blacklisted"] shouldBe false
                }
            }

            `when`("listing every type at once") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("1.1.1.1")
                svc.addUserToBlacklist("alice", "abuse")
                val result = endpointWith(svc).listAll().awaitSingle()
                then("each type reports its own entries") {
                    @Suppress("UNCHECKED_CAST")
                    val ip = result["IP"] as Map<String, Any>

                    @Suppress("UNCHECKED_CAST")
                    val apiKey = result["API_KEY"] as Map<String, Any>
                    ip["count"] shouldBe 1
                    apiKey["count"] shouldBe 0
                }
            }

            `when`("a value containing a slash is stored and then addressed") {
                // A base64 API key can legitimately contain '/'. With a single-segment @Selector
                // such an entry could be created by POST but never read back or deleted.
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                endpoint.add(type = "API_KEY", value = "ab/cd/ef", reason = "leaked", ttlSeconds = null).awaitSingle()
                val checked = endpoint.check(path = arrayOf("API_KEY", "ab", "cd", "ef")).awaitSingle()
                val removed = endpoint.remove(path = arrayOf("API_KEY", "ab", "cd", "ef")).awaitSingle()
                then("the remaining path segments are rejoined into the original value") {
                    checked["value"] shouldBe "ab/cd/ef"
                    checked["blacklisted"] shouldBe true
                    removed["removed"] shouldBe true
                }
            }

            `when`("a value or reason carries newlines aimed at the audit log") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val forged = "mallory\ndecision=BLOCK reason=FORGED ip=9.9.9.9"
                val asValue =
                    endpoint
                        .add(
                            type = "USER",
                            value = forged,
                            reason = null,
                            ttlSeconds = null,
                        ).awaitSingle()
                val asReason =
                    endpoint.add(type = "USER", value = "mallory", reason = forged, ttlSeconds = null).awaitSingle()
                then("a value with a control character is refused — no HTTP path could address it again") {
                    (asValue["error"] as String).startsWith("value must not contain") shouldBe true
                }
                then("a reason is stored as sent — encoding is applied to the log, not the data") {
                    asReason["added"] shouldBe true
                    asReason["reason"] shouldBe forged
                }
                then("the logged form has no line break, space or '=' left to forge a record or field") {
                    BlacklistEndpoint.forLog(forged) shouldBe
                        "mallory%0Adecision%3DBLOCK%20reason%3DFORGED%20ip%3D9.9.9.9"
                    BlacklistEndpoint.forLog("a\u2028b") shouldBe "a%E2%80%A8b"
                }
                then("the logged form still decodes to exactly one stored value") {
                    BlacklistEndpoint.forLog("abc==") shouldBe "abc%3D%3D"
                    BlacklistEndpoint.forLog("50%") shouldBe "50%25"
                    BlacklistEndpoint.forLog("ab_=") shouldBe "ab_%3D"
                    BlacklistEndpoint.forLog("ab=_") shouldBe "ab%3D_"
                    BlacklistEndpoint.forLog("say \"hi\" \\ ok") shouldBe "say%20%22hi%22%20%5C%20ok"
                    BlacklistEndpoint.forLog("a\uD83D\uDE00") shouldBe "a\uD83D\uDE00"
                    BlacklistEndpoint.forLog("a\u202Eb\u200B") shouldBe "a%E2%80%AEb%E2%80%8B"
                }
                then("truncation never splits a surrogate pair, and a lone surrogate logs as U+FFFD") {
                    BlacklistEndpoint.forLog("x".repeat(255) + "\uD83D\uDE00") shouldBe "x".repeat(255) + "…(truncated)"
                    BlacklistEndpoint.forLog("a\uD83Db") shouldBe "a%EF%BF%BDb"
                }
            }

            `when`("ttlSeconds is outside null or 1..MAX_TTL_SECONDS") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val results =
                    listOf(0L, -5L, BlacklistEndpoint.MAX_TTL_SECONDS + 1).map {
                        endpoint.add(type = "IP", value = "1.2.3.4", reason = null, ttlSeconds = it).awaitSingle()
                    }
                val atMax =
                    endpoint
                        .add(
                            type = "IP",
                            value = "1.2.3.5",
                            reason = null,
                            ttlSeconds = BlacklistEndpoint.MAX_TTL_SECONDS,
                        ).awaitSingle()
                then("each is refused instead of becoming permanent or expiring at once; the maximum is kept") {
                    results.forEach { it["error"] shouldBe "ttlSeconds must be null (no expiry) or within 1..31536000" }
                    atMax["added"] shouldBe true
                    svc.isBlacklisted(BlacklistType.IP, "1.2.3.4") shouldBe false
                    svc.isBlacklisted(BlacklistType.IP, "1.2.3.5") shouldBe true
                }
            }

            `when`("an IPv6 address is added in its compressed form") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val added =
                    endpoint
                        .add(
                            type = "IP",
                            value = "2001:db8::1",
                            reason = null,
                            ttlSeconds = null,
                        ).awaitSingle()
                val checked = endpoint.check(path = arrayOf("IP", "2001:db8::1")).awaitSingle()
                then("it is stored in the hostAddress form SecurityFilter compares against") {
                    added["value"] shouldBe "2001:db8:0:0:0:0:0:1"
                    svc.isBlacklisted(BlacklistType.IP, "2001:db8:0:0:0:0:0:1") shouldBe true
                    checked["blacklisted"] shouldBe true
                }
            }

            `when`("an IP-typed value is not an IP literal") {
                val svc = BlacklistService(InMemoryModule())
                val result =
                    endpointWith(
                        svc,
                    ).add(type = "IP", value = "example.com", reason = null, ttlSeconds = null).awaitSingle()
                then("it is refused without a DNS lookup") {
                    result["error"] shouldBe "'example.com' is not an IP address literal"
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("an IP-typed value is a short IPv4 form or carries a stray space") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val short =
                    listOf("127.1", "12345").map {
                        endpoint.add(type = "IP", value = it, reason = null, ttlSeconds = null).awaitSingle()
                    }
                val spaced =
                    endpoint.add(type = "IP", value = " 1.2.3.4", reason = null, ttlSeconds = null).awaitSingle()
                then("short forms are refused instead of being stored as a nonsense address") {
                    short.map { it["error"] } shouldBe
                        listOf("'127.1' is not an IP address literal", "'12345' is not an IP address literal")
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
                then("the error echoes the value as sent, not its audit-log encoding") {
                    spaced["error"] shouldBe "' 1.2.3.4' is not an IP address literal"
                }
            }

            `when`("an IP entry written into the store by hand is not in hostAddress form") {
                // Before the endpoint existed this was the only way to fill the blacklist.
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                listOf("2001:db8::1", "unknown", "10.0.0.0/8").forEach { svc.addIpToBlacklist(it) }
                val removed =
                    listOf(arrayOf("IP", "2001:db8::1"), arrayOf("IP", "unknown"), arrayOf("IP", "10.0.0.0", "8"))
                        .map { endpoint.remove(path = it).awaitSingle() }
                then("DELETE with the value as listed still removes it, and names the key it removed") {
                    removed.map { it["removed"] } shouldBe listOf(true, true, true)
                    removed.map { it["value"] } shouldBe listOf("2001:db8::1", "unknown", "10.0.0.0/8")
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("a junk hand-written key normalises onto a live entry") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                svc.addIpToBlacklist("010.000.000.001")
                svc.addIpToBlacklist("10.0.0.1")
                val removed = endpoint.remove(path = arrayOf("IP", "010.000.000.001")).awaitSingle()
                then("only the key named is removed; the live entry stays") {
                    removed["removed"] shouldBe true
                    removed["value"] shouldBe "010.000.000.001"
                    svc.isBlacklisted(BlacklistType.IP, "10.0.0.1") shouldBe true
                    svc.isBlacklisted(BlacklistType.IP, "010.000.000.001") shouldBe false
                }
            }

            `when`("an entry added through the endpoint is deleted by its compressed IPv6 form") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                endpoint.add(type = "IP", value = "2001:db8::1", reason = null, ttlSeconds = null).awaitSingle()
                val removed = endpoint.remove(path = arrayOf("IP", "2001:db8::1")).awaitSingle()
                then("the hostAddress form is removed as the fallback, and the response names it") {
                    removed["removed"] shouldBe true
                    removed["value"] shouldBe "2001:db8:0:0:0:0:0:1"
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("a value could be stored but not addressed again over HTTP") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val results =
                    listOf(
                        "ab//cd",
                        "/ab",
                        "ab/",
                        "a;b",
                        "a%2Fb",
                        "a?b",
                        "a#b",
                        "CORP\\alice",
                        "a\tb",
                        "a/../b",
                        "./a",
                        "a/.",
                        "a\u2028b",
                        "a\u2029b",
                    ).map {
                        endpoint.add(type = "API_KEY", value = it, reason = null, ttlSeconds = null).awaitSingle()
                    }
                then("each is refused") {
                    results.forEach { (it["error"] as String).startsWith("value must not contain") shouldBe true }
                    svc.list(BlacklistType.API_KEY, 10) shouldBe emptyList()
                }
            }

            `when`("an oversized value or reason is submitted") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val longValue =
                    endpoint.add(type = "IP", value = "x".repeat(300), reason = null, ttlSeconds = null).awaitSingle()
                val longReason =
                    endpoint
                        .add(
                            type = "IP",
                            value = "1.2.3.4",
                            reason = "y".repeat(600),
                            ttlSeconds = null,
                        ).awaitSingle()
                then("both are refused before reaching Redis or the log") {
                    longValue["error"] shouldBe "value exceeds 256 characters"
                    longReason["error"] shouldBe "reason exceeds 512 characters"
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("the store cannot be scanned") {
                // A Redis outage must not render as an empty blacklist.
                val failing =
                    object : RedisModule {
                        override suspend fun set(key: String, value: String, ttlSeconds: Long?) = true

                        override suspend fun get(key: String): String? = null

                        override suspend fun exists(key: String) = false

                        override suspend fun delete(key: String) = true

                        override suspend fun increment(key: String, count: Long, ttlSeconds: Long) = 1L

                        override suspend fun remainingTtl(key: String): Long = -1

                        override suspend fun scanKeys(pattern: String, limit: Int): List<String> =
                            throw IllegalStateException("redis down")
                    }
                val result = endpointWith(BlacklistService(failing)).listType(type = "IP").awaitSingle()
                then("the response says so instead of reporting count 0") {
                    result["count"] shouldBe null
                    result["error"] shouldBe "listing unavailable — the blacklist store could not be scanned"
                    result["detail"] shouldBe "redis down"
                }
            }

            `when`("the scan throws a CancellationException while the request is still live") {
                val cancelling =
                    object : RedisModule by InMemoryModule() {
                        override suspend fun scanKeys(pattern: String, limit: Int): List<String> =
                            throw CancellationException("scan aborted by the client library")
                    }
                val result = endpointWith(BlacklistService(cancelling)).listType(type = "IP").awaitSingle()
                then("it is reported as a failed scan, not dropped as a cancelled request") {
                    result["error"] shouldBe "listing unavailable — the blacklist store could not be scanned"
                }
            }

            `when`("more entries exist than the configured list limit") {
                val svc = BlacklistService(InMemoryModule())
                repeat(5) { svc.addIpToBlacklist("10.0.0.$it") }
                val result = endpointWith(svc, listLimit = 2).listType(type = "IP").awaitSingle()
                then("the response says it is truncated so count is not read as a total") {
                    result["count"] shouldBe 2
                    result["truncated"] shouldBe true
                }
            }

            `when`("the entries exactly fill the limit") {
                val svc = BlacklistService(InMemoryModule())
                repeat(2) { svc.addIpToBlacklist("10.0.1.$it") }
                val result = endpointWith(svc, listLimit = 2).listType(type = "IP").awaitSingle()
                then("the listing is complete, so truncated is false") {
                    result["count"] shouldBe 2
                    result["truncated"] shouldBe false
                }
            }

            `when`("the entries fit within the limit") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("10.0.0.1")
                val result = endpointWith(svc, listLimit = 10).listType(type = "IP").awaitSingle()
                then("truncated is false") {
                    result["truncated"] shouldBe false
                }
            }
        }
    })
