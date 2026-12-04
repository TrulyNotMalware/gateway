package dev.notypie.gateway.endpoints

import dev.notypie.gateway.configurations.AppConfig
import dev.notypie.gateway.service.BlacklistService
import dev.notypie.gateway.service.BlacklistType
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.reactor.mono
import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation
import org.springframework.boot.actuate.endpoint.annotation.Endpoint
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation
import org.springframework.boot.actuate.endpoint.annotation.Selector
import org.springframework.boot.actuate.endpoint.annotation.Selector.Match
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import java.net.InetAddress

/**
 * Read/write access to the blacklist, served on the **management port** (8081).
 *
 * Why an actuator endpoint rather than a `@RestController`: a controller would be published on
 * the public port (8080). Actuator endpoints live on `management.server.port`, which
 * `k8s/networkpolicy.yaml` only admits traffic to from the `monitoring` namespace.
 *
 * Before this existed, `BlacklistService`'s write methods had no caller anywhere in the
 * application — the blacklist could only be populated by writing `blacklist:*` keys into Redis
 * by hand, while `enable-blacklist: true` suggested a working feature.
 *
 * ### Security
 * The management port carries **no authentication**. Its only protection is the NetworkPolicy,
 * so anything running in `monitoring` can reach a write operation here. The endpoint is
 * therefore **disabled by default** and must be turned on deliberately with
 * `app.config.blacklist.admin-enabled=true`, on top of adding `blacklist` to
 * `management.endpoints.web.exposure.include`. Turn it on only where the NetworkPolicy is
 * actually enforced (the CNI must support it — plain flannel does not).
 *
 * ### Operations
 * ```
 * GET    /actuator/blacklist                 # counts + entries for every type
 * GET    /actuator/blacklist/{type}          # entries of one type (IP | USER | API_KEY)
 * GET    /actuator/blacklist/{type}/{value}  # is this value blacklisted?
 * POST   /actuator/blacklist                 # {"type","value","reason","ttlSeconds"}
 * DELETE /actuator/blacklist/{type}/{value}
 * ```
 *
 * `check` and `remove` take `/{type}/{value}` as ONE `Match.ALL_REMAINING` selector and split
 * it themselves. A value may legitimately contain `/` (a base64 API key), so the value needs a
 * catch-all; and the catch-all cannot follow a separate `{type}` selector, because Boot 4.2 fills
 * an `ALL_REMAINING` argument from the first variable segment of the pattern onwards
 * (`PathPattern.extractPathWithinPattern`) — with `/{type}/{*value}` the value arrived as
 * `IP/127.0.0.1`, so a lookup or delete never matched the stored key.
 */
@Component
@Endpoint(id = "blacklist")
@ConditionalOnProperty(prefix = "app.config.blacklist", name = ["admin-enabled"], havingValue = "true")
class BlacklistEndpoint(
    private val blacklistService: BlacklistService,
    private val appConfig: AppConfig,
) {
    private val auditLogger = KotlinLogging.logger("AUDIT")

    @ReadOperation
    fun listAll(): Mono<Map<String, Any>> =
        mono {
            BlacklistType.entries.associate { type -> type.name to listingFor(type) }
        }

    @ReadOperation
    fun listType(
        @Selector type: String,
    ): Mono<Map<String, Any>> =
        mono {
            val parsed = parseType(type) ?: return@mono errorFor(type)
            listingFor(parsed) + ("type" to parsed.name)
        }

    @ReadOperation
    fun check(
        @Selector(match = Match.ALL_REMAINING) path: Array<String>,
    ): Mono<Map<String, Any>> =
        mono {
            val (rawType, raw) = splitTarget(path) ?: return@mono missingValue()
            val parsed = parseType(rawType) ?: return@mono errorFor(rawType)
            val target = normalize(parsed, raw) ?: return@mono notAnIp(raw)
            mapOf(
                "type" to parsed.name,
                "value" to target,
                "blacklisted" to blacklistService.isBlacklisted(parsed, target),
            )
        }

    /**
     * `ttlSeconds` null means no expiry — an entry that has to be removed by hand. Prefer a TTL
     * for anything automated so a false positive ages out on its own. Anything else must be within
     * `1..MAX_TTL_SECONDS`: Redis refuses a non-positive TTL while the in-memory store turned it
     * into a permanent entry, and a huge one overflowed the in-memory expiry into the past.
     *
     * An IP is stored in the form `SecurityFilter` compares against (`InetAddress.hostAddress`), so
     * `2001:db8::1` and `2001:db8:0:0:0:0:0:1` are the same entry.
     */
    @WriteOperation
    fun add(
        type: String,
        value: String,
        reason: String?,
        ttlSeconds: Long?,
    ): Mono<Map<String, Any>> =
        mono {
            val parsed = parseType(type) ?: return@mono errorFor(type)
            if (value.isBlank()) {
                return@mono mapOf("error" to "value must not be blank")
            }
            if (value.length > MAX_VALUE_LENGTH) {
                return@mono mapOf("error" to "value exceeds $MAX_VALUE_LENGTH characters")
            }
            if (!isAddressable(value)) {
                return@mono mapOf(
                    "error" to
                        "value must not contain an empty path segment ('//', or a leading or trailing '/') " +
                        "or any of ; % ? # — it could be stored but never checked or deleted over HTTP",
                )
            }
            val target = normalize(parsed, value) ?: return@mono notAnIp(value)
            if ((reason?.length ?: 0) > MAX_REASON_LENGTH) {
                return@mono mapOf("error" to "reason exceeds $MAX_REASON_LENGTH characters")
            }
            if (ttlSeconds != null && ttlSeconds !in 1..MAX_TTL_SECONDS) {
                return@mono mapOf("error" to "ttlSeconds must be null (no expiry) or within 1..$MAX_TTL_SECONDS")
            }
            val stored = reason?.takeIf { it.isNotBlank() } ?: "manual"
            val ok = blacklistService.add(parsed, target, stored, ttlSeconds)
            auditLogger.warn {
                "decision=BLACKLIST_ADD type=${parsed.name} value=${forLog(target)} " +
                    "reason=${forLog(stored)} ttlSeconds=$ttlSeconds ok=$ok"
            }
            mapOf("type" to parsed.name, "value" to target, "reason" to stored, "added" to ok)
        }

    @DeleteOperation
    fun remove(
        @Selector(match = Match.ALL_REMAINING) path: Array<String>,
    ): Mono<Map<String, Any>> =
        mono {
            val (rawType, raw) = splitTarget(path) ?: return@mono missingValue()
            val parsed = parseType(rawType) ?: return@mono errorFor(rawType)
            val target = normalize(parsed, raw) ?: return@mono notAnIp(raw)
            val removed = blacklistService.remove(parsed, target)
            auditLogger.warn {
                "decision=BLACKLIST_REMOVE type=${parsed.name} value=${forLog(target)} removed=$removed"
            }
            mapOf("type" to parsed.name, "value" to target, "removed" to removed)
        }

    /**
     * A Redis outage must not render as an empty blacklist. `scanKeys` propagates its failure
     * (unlike the other read paths, which degrade quietly), so the listing reports the error
     * explicitly — an operator reading `count: 0` would otherwise conclude nothing is blocked
     * when the truth is that we cannot tell.
     */
    private suspend fun listingFor(type: BlacklistType): Map<String, Any> =
        try {
            val listing = blacklistService.listing(type, appConfig.blacklist.adminListLimit)
            mapOf(
                "count" to listing.entries.size,
                // A listing cut at the cap is a partial view; say so rather than letting the
                // caller read `count` as a total.
                "truncated" to listing.truncated,
                "entries" to listing.entries,
            )
        } catch (e: CancellationException) {
            // A cancelled request rethrows; a CancellationException raised as an error while the
            // request is still live is a failed scan like any other (the policy SecurityFilter and
            // the Redis module follow).
            currentCoroutineContext().ensureActive()
            listingFailure(type, e)
        } catch (e: Exception) {
            listingFailure(type, e)
        }

    private fun listingFailure(type: BlacklistType, e: Exception): Map<String, Any> {
        auditLogger.warn { "decision=BLACKLIST_LIST_FAILED type=${type.name} error=${forLog(e.message ?: "unknown")}" }
        return mapOf(
            "error" to "listing unavailable — the blacklist store could not be scanned",
            "detail" to forLog(e.message ?: e::class.java.simpleName),
        )
    }

    /**
     * Whether `GET`/`DELETE /{type}/{value}` can address [value] again. Boot drops empty path
     * segments, strips `;` parameters and percent-decodes each segment, and `?`/`#` end the path, so
     * such a value could be POSTed but never read back or deleted.
     */
    private fun isAddressable(value: String): Boolean =
        value.split('/').none { it.isEmpty() } && value.none { it in UNADDRESSABLE_CHARS }

    /** IP entries in `hostAddress` form; null when an IP-typed value is not an IP literal (no DNS lookup). */
    private fun normalize(type: BlacklistType, value: String): String? =
        if (type != BlacklistType.IP) {
            value
        } else {
            try {
                InetAddress.ofLiteral(value).hostAddress
            } catch (e: IllegalArgumentException) {
                null
            }
        }

    private fun notAnIp(raw: String): Map<String, Any> =
        mapOf(
            "error" to "'${forLog(raw)}' is not an IP address literal",
        )

    /** `[type, v1, v2, ...]` → `type` and the value rejoined with `/`; null when no value is given. */
    private fun splitTarget(path: Array<String>): Pair<String, String>? =
        if (path.size < 2) null else path.first() to path.drop(1).joinToString("/")

    private fun missingValue(): Map<String, Any> = mapOf("error" to "expected /{type}/{value}")

    private fun parseType(raw: String): BlacklistType? =
        BlacklistType.entries.firstOrNull {
            it.name.equals(raw, ignoreCase = true)
        }

    private fun errorFor(raw: String): Map<String, Any> =
        mapOf(
            "error" to "unknown blacklist type '$raw'",
            "supported" to BlacklistType.entries.map { it.name },
        )

    companion object {
        const val MAX_VALUE_LENGTH = 256
        const val MAX_REASON_LENGTH = 512
        const val MAX_LOGGED_LENGTH = 256
        const val MAX_TTL_SECONDS = 365L * 24 * 60 * 60
        private const val UNADDRESSABLE_CHARS = ";%?#"

        /**
         * Caller-supplied text reaches the AUDIT log, which is line-oriented and parsed downstream.
         * Control characters could forge whole records, and whitespace or `=` could forge fields
         * (`1.2.3.4 ok=true` placed before the real `ok=`), so all three become `_`. The management
         * port has no caller authentication — "the caller is trusted" is not an argument here.
         */
        internal fun forLog(raw: String): String {
            val cleaned =
                raw
                    .map {
                        if (it.isISOControl() || it.isWhitespace() || Character.isSpaceChar(it) ||
                            it == '='
                        ) {
                            '_'
                        } else {
                            it
                        }
                    }.joinToString("")
            return if (cleaned.length <=
                MAX_LOGGED_LENGTH
            ) {
                cleaned
            } else {
                cleaned.take(MAX_LOGGED_LENGTH) + "…(truncated)"
            }
        }
    }
}
