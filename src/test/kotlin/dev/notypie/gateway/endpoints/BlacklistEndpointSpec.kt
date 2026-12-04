package dev.notypie.gateway.endpoints

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.notypie.gateway.configurations.AppConfig
import dev.notypie.gateway.modules.redis.InMemoryModule
import dev.notypie.gateway.modules.redis.RedisModule
import dev.notypie.gateway.service.BlacklistService
import dev.notypie.gateway.service.BlacklistType
import dev.notypie.gateway.service.apiKeyDigest
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.reactor.awaitSingle
import org.slf4j.LoggerFactory
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse
import reactor.core.publisher.Mono
import kotlin.coroutines.cancellation.CancellationException

private suspend fun Mono<WebEndpointResponse<Map<String, Any>>>.awaitBody(): Map<String, Any> =
    checkNotNull(awaitSingle().body)

private suspend fun Mono<WebEndpointResponse<Map<String, Any>>>.awaitStatus(): Int = awaitSingle().status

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
                    endpoint.add(type = "ip", value = "1.2.3.4", reason = "scanner", ttlSeconds = null).awaitBody()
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
                    ).add(type = "USER", value = "mallory", reason = null, ttlSeconds = 60).awaitBody()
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
                    ).add(type = "IP", value = "   ", reason = null, ttlSeconds = null).awaitBody()
                then("it is rejected and nothing is written") {
                    result["error"] shouldBe "value must not be blank"
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("a value or reason is made only of invisible characters") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val zeroWidth =
                    endpoint.add(type = "USER", value = "\u200B", reason = null, ttlSeconds = null).awaitBody()
                val invisibleReason =
                    endpoint
                        .add(
                            type = "USER",
                            value = "mallory",
                            reason = "\u200B\u200B",
                            ttlSeconds = null,
                        ).awaitBody()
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
                    endpoint.add(type = "IP", value = "1.2.3.4", reason = null, ttlSeconds = 1).awaitBody()
                val maxValue =
                    endpoint
                        .add(
                            type = "USER",
                            value = "u".repeat(BlacklistEndpoint.MAX_VALUE_LENGTH),
                            reason = "r".repeat(BlacklistEndpoint.MAX_REASON_LENGTH),
                            ttlSeconds = null,
                        ).awaitBody()
                then("they are accepted") {
                    oneSecond["added"] shouldBe true
                    maxValue["added"] shouldBe true
                }
            }

            `when`("an entry that does not exist is removed, or a non-IP is checked as an IP") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val removed = endpoint.remove(path = arrayOf("USER", "nobody")).awaitBody()
                val checked = endpoint.check(path = arrayOf("IP", "example.com")).awaitBody()
                then("remove answers false and check reports the type error") {
                    removed["removed"] shouldBe false
                    checked["error"] shouldBe "'example.com' is not an IP address literal"
                }
            }

            `when`("an unknown type is used") {
                val svc = BlacklistService(InMemoryModule())
                val result = endpointWith(svc).check(path = arrayOf("banana", "x")).awaitBody()
                then("the supported types are reported back instead of a 500") {
                    result["error"] shouldBe "unknown blacklist type 'banana'"
                    result["supported"] shouldBe listOf("IP", "USER", "API_KEY")
                }
            }

            `when`("a check or delete names a type but no value, or a value in both places") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("5.5.5.5")
                val endpoint = endpointWith(svc)
                val checked = endpoint.check(path = arrayOf("IP")).awaitSingle()
                val removed = endpoint.remove(path = arrayOf("IP")).awaitSingle()
                val both = endpoint.remove(path = arrayOf("IP", "5.5.5.5"), value = "5.5.5.5").awaitSingle()
                then("400 is returned and nothing is removed") {
                    listOf(checked, removed, both).forEach {
                        it.status shouldBe 400
                        it.body?.get("error") shouldBe
                            "expected exactly one value: /{type}/{value} or /{type}?value={value}"
                    }
                    svc.isBlacklisted(BlacklistType.IP, "5.5.5.5") shouldBe true
                }
            }

            `when`("an entry is checked and then removed") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                svc.addIpToBlacklist("5.5.5.5")
                val before = endpoint.check(path = arrayOf("IP", "5.5.5.5")).awaitBody()
                val removal = endpoint.remove(path = arrayOf("IP", "5.5.5.5")).awaitBody()
                val after = endpoint.check(path = arrayOf("IP", "5.5.5.5")).awaitBody()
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
                val result = endpointWith(svc).listAll().awaitBody()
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
                endpoint.add(type = "USER", value = "ab/cd/ef", reason = "leaked", ttlSeconds = null).awaitBody()
                val checked = endpoint.check(path = arrayOf("USER", "ab", "cd", "ef")).awaitBody()
                val removed = endpoint.remove(path = arrayOf("USER", "ab", "cd", "ef")).awaitBody()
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
                        ).awaitBody()
                val asReason =
                    endpoint.add(type = "USER", value = "mallory", reason = forged, ttlSeconds = null).awaitBody()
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
                        endpoint.add(type = "IP", value = "1.2.3.4", reason = null, ttlSeconds = it).awaitBody()
                    }
                val atMax =
                    endpoint
                        .add(
                            type = "IP",
                            value = "1.2.3.5",
                            reason = null,
                            ttlSeconds = BlacklistEndpoint.MAX_TTL_SECONDS,
                        ).awaitBody()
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
                        ).awaitBody()
                val checked = endpoint.check(path = arrayOf("IP", "2001:db8::1")).awaitBody()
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
                    ).add(type = "IP", value = "example.com", reason = null, ttlSeconds = null).awaitBody()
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
                        endpoint.add(type = "IP", value = it, reason = null, ttlSeconds = null).awaitBody()
                    }
                val spaced =
                    endpoint.add(type = "IP", value = " 1.2.3.4", reason = null, ttlSeconds = null).awaitBody()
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
                        .map { endpoint.remove(path = it).awaitBody() }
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
                val removed = endpoint.remove(path = arrayOf("IP", "010.000.000.001")).awaitBody()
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
                endpoint.add(type = "IP", value = "2001:db8::1", reason = null, ttlSeconds = null).awaitBody()
                val removed = endpoint.remove(path = arrayOf("IP", "2001:db8::1")).awaitBody()
                then("the hostAddress form is removed as the fallback, and the response names it") {
                    removed["removed"] shouldBe true
                    removed["value"] shouldBe "2001:db8:0:0:0:0:0:1"
                    svc.list(BlacklistType.IP, 10) shouldBe emptyList()
                }
            }

            `when`("a value the path form cannot carry is added, checked and removed with ?value=") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val values =
                    listOf("/ab+c==", "ab//cd", "ab/", "a;b", "a%2Fb", "a?b", "a#b", "CORP\\alice", "a/../b", "./a")
                val added =
                    values.map {
                        endpoint
                            .add(
                                type = "API_KEY",
                                value = it,
                                reason = null,
                                ttlSeconds = null,
                            ).awaitSingle()
                    }
                val checked = values.map { endpoint.listType(type = "API_KEY", value = it).awaitBody() }
                val removed = values.map { endpoint.remove(path = arrayOf("API_KEY"), value = it).awaitBody() }
                then("each is stored, found and removed by the value exactly as given") {
                    added.forEach { it.status shouldBe 200 }
                    checked.forEach { it["blacklisted"] shouldBe true }
                    removed.forEach { it["removed"] shouldBe true }
                    svc.list(BlacklistType.API_KEY, 20) shouldBe emptyList()
                }
            }

            `when`("an IPv6 address with a zone id is added and checked with ?value=") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val added = endpoint.add(type = "IP", value = "fe80::1%1", reason = null, ttlSeconds = null).awaitBody()
                val checked = endpoint.listType(type = "IP", value = "fe80::1%1").awaitBody()
                then("it is stored in hostAddress form with the zone id and found again") {
                    added["value"] shouldBe "fe80:0:0:0:0:0:0:1%1"
                    checked["blacklisted"] shouldBe true
                }
            }

            `when`("?value= is blank or carries a space (an unencoded '+')") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                endpoint.add(type = "API_KEY", value = "ab+cd==", reason = null, ttlSeconds = null).awaitBody()
                val results =
                    listOf(
                        endpoint.listType(type = "API_KEY", value = "ab cd==").awaitSingle(),
                        endpoint.remove(path = arrayOf("API_KEY"), value = "ab cd==").awaitSingle(),
                        endpoint.check(path = arrayOf("API_KEY", "x"), value = "ab cd==").awaitSingle(),
                        endpoint.listType(type = "API_KEY", value = "").awaitSingle(),
                        endpoint.remove(path = arrayOf("API_KEY"), value = " ").awaitSingle(),
                    )
                then("400 is returned instead of answering for a different value, and nothing is removed") {
                    results.forEach { it.status shouldBe 400 }
                    results[0].body?.get("error") shouldBe "?value= must not contain a space; send '+' as %2B"
                    results[3].body?.get("error") shouldBe "value must not be blank"
                    svc.isBlacklisted(BlacklistType.API_KEY, "ab+cd==") shouldBe true
                }
            }

            `when`("the existing entry cannot be read during a replace") {
                val inner = InMemoryModule()
                val unreadable =
                    object : RedisModule by inner {
                        override suspend fun get(key: String): String? = throw IllegalStateException("redis down")
                    }
                val svc = BlacklistService(inner)
                svc.add(BlacklistType.USER, "trent", "permanent")
                val replaced =
                    endpointWith(BlacklistService(unreadable))
                        .add(type = "USER", value = "trent", reason = "short", ttlSeconds = 60, replace = true)
                        .awaitSingle()
                then("503 is returned and the ban is not overwritten without a record of it") {
                    replaced.status shouldBe 503
                    svc.find(BlacklistType.USER, "trent") shouldBe BlacklistService.Entry("trent", "permanent", -1)
                }
            }

            `when`("a value carries a control character or a line or paragraph separator") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val results =
                    listOf("a\tb", "a\u0000b", "a\u2028b", "a\u2029b").map {
                        endpoint.add(type = "API_KEY", value = it, reason = null, ttlSeconds = null).awaitSingle()
                    }
                then("each is refused with 400") {
                    results.forEach {
                        it.status shouldBe 400
                        (it.body?.get("error") as String).startsWith("value must not contain") shouldBe true
                    }
                    svc.list(BlacklistType.API_KEY, 10) shouldBe emptyList()
                }
            }

            `when`("an oversized value or reason is submitted") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val longValue =
                    endpoint.add(type = "IP", value = "x".repeat(300), reason = null, ttlSeconds = null).awaitBody()
                val longReason =
                    endpoint
                        .add(
                            type = "IP",
                            value = "1.2.3.4",
                            reason = "y".repeat(600),
                            ttlSeconds = null,
                        ).awaitBody()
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

                        override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean = true

                        override suspend fun get(key: String): String? = null

                        override suspend fun exists(key: String) = false

                        override suspend fun delete(key: String) = true

                        override suspend fun increment(key: String, count: Long, ttlSeconds: Long) = 1L

                        override suspend fun remainingTtl(key: String): Long = -1

                        override suspend fun scanKeys(pattern: String, limit: Int): List<String> =
                            throw IllegalStateException("redis down")
                    }
                val result = endpointWith(BlacklistService(failing)).listType(type = "IP").awaitSingle()
                val all = endpointWith(BlacklistService(failing)).listAll().awaitSingle()
                then("the response says so with 503 instead of reporting count 0") {
                    result.status shouldBe 503
                    result.body?.get("count") shouldBe null
                    result.body?.get("error") shouldBe "blacklist store unavailable — list could not be completed"
                    result.body?.get("detail") shouldBe "redis down"
                    all.status shouldBe 503
                }
            }

            `when`("the scan throws a CancellationException while the request is still live") {
                val cancelling =
                    object : RedisModule by InMemoryModule() {
                        override suspend fun scanKeys(pattern: String, limit: Int): List<String> =
                            throw CancellationException("scan aborted by the client library")
                    }
                val result = endpointWith(BlacklistService(cancelling)).listType(type = "IP").awaitBody()
                then("it is reported as a failed scan, not dropped as a cancelled request") {
                    result["error"] shouldBe "blacklist store unavailable — list could not be completed"
                }
            }

            `when`("a request is rejected") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                val statuses =
                    listOf(
                        endpoint.add(type = "HOST", value = "x", reason = null, ttlSeconds = null).awaitStatus(),
                        endpoint.listType(type = "HOST").awaitStatus(),
                        endpoint.check(path = arrayOf("HOST", "x")).awaitStatus(),
                        endpoint.add(type = "IP", value = "127.1", reason = null, ttlSeconds = null).awaitStatus(),
                        endpoint.add(type = "IP", value = "1.2.3.4", reason = null, ttlSeconds = 0).awaitStatus(),
                        endpoint.listType(type = "IP", value = "not-an-ip").awaitStatus(),
                    )
                then("the status is 400, not 200 with an error body") {
                    statuses.forEach { it shouldBe 400 }
                }
            }

            `when`("a value that is already blacklisted is added again") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                endpoint.add(type = "IP", value = "6.6.6.6", reason = "permanent", ttlSeconds = null).awaitBody()
                val again =
                    endpoint
                        .add(
                            type = "IP",
                            value = "6.6.6.6",
                            reason = "short",
                            ttlSeconds = 60,
                        ).awaitSingle()
                val kept = svc.find(BlacklistType.IP, "6.6.6.6")
                then("it is refused with 409 and the existing entry, which keeps its reason and no expiry") {
                    again.status shouldBe 409
                    again.body?.get("added") shouldBe false
                    again.body?.get("existing") shouldBe BlacklistService.Entry("6.6.6.6", "permanent", -1)
                    kept shouldBe BlacklistService.Entry("6.6.6.6", "permanent", -1)
                }
            }

            `when`("a value that is already blacklisted is added again with replace") {
                val svc = BlacklistService(InMemoryModule())
                val endpoint = endpointWith(svc)
                endpoint.add(type = "IP", value = "6.6.6.7", reason = "first", ttlSeconds = null).awaitBody()
                val replaced =
                    endpoint
                        .add(type = "IP", value = "6.6.6.7", reason = "second", ttlSeconds = 60, replace = true)
                        .awaitSingle()
                val now = svc.find(BlacklistType.IP, "6.6.6.7")
                then("the entry is overwritten and the response names what it replaced") {
                    replaced.status shouldBe 200
                    replaced.body?.get("replaced") shouldBe true
                    replaced.body?.get("previous") shouldBe BlacklistService.Entry("6.6.6.7", "first", -1)
                    now?.reason shouldBe "second"
                    (now?.ttlSeconds ?: 0) shouldBeInRange 1L..60L
                }
            }

            `when`("a replace is not acknowledged by the store") {
                val inner = InMemoryModule()
                val unacknowledged =
                    object : RedisModule by inner {
                        override suspend fun set(key: String, value: String, ttlSeconds: Long?): Boolean = false
                    }
                val endpoint = endpointWith(BlacklistService(unacknowledged))
                endpoint.add(type = "USER", value = "eve", reason = "first", ttlSeconds = null).awaitBody()
                val replaced =
                    endpoint
                        .add(
                            type = "USER",
                            value = "eve",
                            reason = "second",
                            ttlSeconds = null,
                            replace = true,
                        ).awaitSingle()
                then("503 is returned, not added:true") {
                    replaced.status shouldBe 503
                    replaced.body?.get("added") shouldBe null
                }
            }

            `when`("the store fails during an add, a check or a remove") {
                val down =
                    object : RedisModule by InMemoryModule() {
                        override suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long?): Boolean =
                            throw IllegalStateException("redis down")

                        override suspend fun exists(key: String): Boolean = throw IllegalStateException("redis down")

                        override suspend fun delete(key: String): Boolean = throw IllegalStateException("redis down")
                    }
                val endpoint = endpointWith(BlacklistService(down))
                val added = endpoint.add(type = "IP", value = "7.7.7.7", reason = null, ttlSeconds = null).awaitSingle()
                val checked = endpoint.check(path = arrayOf("IP", "7.7.7.7")).awaitSingle()
                val removed = endpoint.remove(path = arrayOf("IP", "7.7.7.7")).awaitSingle()
                then("each answers 503 instead of a result that reads as 'no such entry'") {
                    listOf(added, checked, removed).forEach {
                        it.status shouldBe 503
                        it.body?.get("detail") shouldBe "redis down"
                    }
                    removed.body?.get("removed") shouldBe null
                    checked.body?.get("blacklisted") shouldBe null
                }
            }

            `when`("an API key is added, listed, checked and removed") {
                val module = InMemoryModule()
                val svc = BlacklistService(module)
                val endpoint = endpointWith(svc)
                val key = "sk-live-plaintext/AAAA=="
                val shown = "sha256:${apiKeyDigest(key)}"
                val audit = LoggerFactory.getLogger("AUDIT") as Logger
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                audit.addAppender(appender)
                val responses =
                    try {
                        listOf(
                            endpoint.add(type = "API_KEY", value = key, reason = null, ttlSeconds = null).awaitBody(),
                            endpoint.add(type = "API_KEY", value = key, reason = null, ttlSeconds = null).awaitBody(),
                            endpoint.listType(type = "API_KEY").awaitBody(),
                            endpoint.listType(type = "API_KEY", value = key).awaitBody(),
                            endpoint.remove(path = arrayOf("API_KEY"), value = key).awaitBody(),
                        )
                    } finally {
                        audit.detachAppender(appender)
                    }
                val storedKeys = module.scanKeys("blacklist:api_key*", 10)
                then("only its digest is stored, returned and logged") {
                    responses[0]["value"] shouldBe shown
                    responses[1]["value"] shouldBe shown
                    @Suppress("UNCHECKED_CAST")
                    (responses[2]["entries"] as List<BlacklistService.Entry>).single().value shouldBe shown
                    responses[3]["value"] shouldBe shown
                    responses[3]["blacklisted"] shouldBe true
                    responses[4]["value"] shouldBe shown
                    responses[4]["removed"] shouldBe true
                    responses.forEach { it.toString() shouldNotContain "plaintext" }
                    appender.list.size shouldBe 3
                    appender.list.forEach { it.formattedMessage shouldNotContain "plaintext" }
                    storedKeys shouldBe emptyList()
                }
            }

            `when`("more entries exist than the configured list limit") {
                val svc = BlacklistService(InMemoryModule())
                repeat(5) { svc.addIpToBlacklist("10.0.0.$it") }
                val result = endpointWith(svc, listLimit = 2).listType(type = "IP").awaitBody()
                then("the response says it is truncated so count is not read as a total") {
                    result["count"] shouldBe 2
                    result["truncated"] shouldBe true
                }
            }

            `when`("the entries exactly fill the limit") {
                val svc = BlacklistService(InMemoryModule())
                repeat(2) { svc.addIpToBlacklist("10.0.1.$it") }
                val result = endpointWith(svc, listLimit = 2).listType(type = "IP").awaitBody()
                then("the listing is complete, so truncated is false") {
                    result["count"] shouldBe 2
                    result["truncated"] shouldBe false
                }
            }

            `when`("the entries fit within the limit") {
                val svc = BlacklistService(InMemoryModule())
                svc.addIpToBlacklist("10.0.0.1")
                val result = endpointWith(svc, listLimit = 10).listType(type = "IP").awaitBody()
                then("truncated is false") {
                    result["truncated"] shouldBe false
                }
            }
        }
    })
