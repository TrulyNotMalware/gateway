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
 *
 * Because the value travels in the path, a value Spring cannot route back is refused by [add]
 * (see [isAddressable]). A standard-base64 API key that starts with `/` or contains `//` is
 * therefore one that cannot be blacklisted here at all.
 */
@Component
@Endpoint(id = "blacklist")
@ConditionalOnProperty(prefix = "app.config.blacklist", name = ["admin-enabled"], havingValue = "true")
class BlacklistEndpoint(
    private val blacklistService: BlacklistService,
    private val appConfig: AppConfig,
) {
    private val auditLogger = KotlinLogging.logger("AUDIT")
    private val logger = KotlinLogging.logger {}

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
            // Answers whether SecurityFilter would block this value, so an IP is looked up only
            // in the hostAddress form SecurityFilter compares against.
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
            // isBlank() alone lets through text of only zero-width or other invisible characters.
            if (isInvisible(value)) {
                return@mono mapOf("error" to "value must not be blank")
            }
            if (value.length > MAX_VALUE_LENGTH) {
                return@mono mapOf("error" to "value exceeds $MAX_VALUE_LENGTH characters")
            }
            if (!isAddressable(value)) {
                return@mono mapOf(
                    "error" to
                        "value must not contain an empty, '.' or '..' path segment (including a leading or " +
                        "trailing '/'), a control character, a line or paragraph separator, or any of " +
                        "; % ? # \\ — it could be stored but never checked or deleted over HTTP",
                )
            }
            val target = normalize(parsed, value) ?: return@mono notAnIp(value)
            if ((reason?.length ?: 0) > MAX_REASON_LENGTH) {
                return@mono mapOf("error" to "reason exceeds $MAX_REASON_LENGTH characters")
            }
            if (ttlSeconds != null && ttlSeconds !in 1..MAX_TTL_SECONDS) {
                return@mono mapOf("error" to "ttlSeconds must be null (no expiry) or within 1..$MAX_TTL_SECONDS")
            }
            val stored = reason?.takeUnless { isInvisible(it) } ?: "manual"
            val ok = blacklistService.add(type = parsed, value = target, reason = stored, ttlSeconds = ttlSeconds)
            auditLogger.warn {
                "decision=BLACKLIST_ADD type=${parsed.name} value=${forLog(target)} " +
                    "reason=${forLog(stored)} ttlSeconds=${ttlSeconds ?: "none"} ok=$ok"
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
            // The value exactly as given is deleted first: before this endpoint, IP entries could only
            // be written into Redis by hand, so one may be in a form SecurityFilter never matched
            // (`2001:db8::1`, `10.0.0.0/8`, `unknown`) and must still be removable. Only when that key
            // is absent is the hostAddress form tried (`2001:db8::1` added through this endpoint).
            // Deleting both would let a junk key like `010.000.000.001` take the live `10.0.0.1`
            // entry with it.
            val normalized = normalize(parsed, raw)
            val removedKey =
                when {
                    blacklistService.remove(parsed, raw) -> raw
                    normalized != null && normalized != raw && blacklistService.remove(parsed, normalized) ->
                        normalized
                    else -> null
                }
            val shown = removedKey ?: normalized ?: raw
            auditLogger.warn {
                "decision=BLACKLIST_REMOVE type=${parsed.name} value=${forLog(shown)} " +
                    "requested=${forLog(raw)} removed=${removedKey != null}"
            }
            mapOf("type" to parsed.name, "value" to shown, "removed" to (removedKey != null))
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
        val detail = e.message ?: e::class.java.simpleName
        logger.warn(e) { "blacklist listing failed type=${type.name}" }
        auditLogger.warn { "decision=BLACKLIST_LIST_FAILED type=${type.name} error=${forLog(detail)}" }
        return mapOf(
            "error" to "listing unavailable — the blacklist store could not be scanned",
            "detail" to forResponse(detail),
        )
    }

    /**
     * Whether `GET`/`DELETE /{type}/{value}` can address [value] again; otherwise it could be POSTed
     * but never read back or deleted.
     * - Boot 4.2 builds the `ALL_REMAINING` selector from the decoded, non-empty path segments, so
     *   an empty segment is lost.
     * - Spring Security's `StrictServerWebExchangeFirewall` refuses a path with `;`, an encoded `%`,
     *   a backslash, NUL/CR/LF, U+2028/U+2029 or a `.`/`..` segment (and clients collapse dot
     *   segments before sending).
     * - Other control characters pass the firewall; they are refused as a precaution.
     * - `?` and `#` round-trip only when the caller encodes them; they are refused so that an
     *   unencoded `curl` cannot silently address a different value.
     */
    private fun isAddressable(value: String): Boolean =
        value.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            value.none { it in UNADDRESSABLE_CHARS || it.isISOControl() }

    /**
     * IP entries in `hostAddress` form (IPv6 uncompressed); null when an IP-typed value is not a
     * dotted-quad IPv4 or an IPv6 literal. `ofLiteral` does no DNS lookup, but it also accepts short
     * IPv4 forms (`127.1`, `12345` → `0.0.48.57`), so a user id posted as an IP by mistake would be
     * stored as a nonsense address; those are refused. An IPv6 zone id (`fe80::1%1`) cannot get here,
     * because `%` is not addressable.
     */
    private fun normalize(type: BlacklistType, value: String): String? =
        when (type) {
            BlacklistType.USER, BlacklistType.API_KEY -> value
            BlacklistType.IP ->
                if (':' !in value && value.count { it == '.' } != 3) {
                    null
                } else {
                    try {
                        InetAddress.ofLiteral(value).hostAddress
                    } catch (e: IllegalArgumentException) {
                        null
                    }
                }
        }

    /** True for empty text and text of only whitespace, control or format (zero-width, bidi) characters. */
    private fun isInvisible(text: String): Boolean =
        text.all {
            it.isWhitespace() || it.isISOControl() || Character.isSpaceChar(it) ||
                Character.getType(it) == Character.FORMAT.toInt()
        }

    private fun notAnIp(raw: String): Map<String, Any> =
        mapOf(
            "error" to "'${forResponse(raw)}' is not an IP address literal",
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
            "error" to "unknown blacklist type '${forResponse(raw)}'",
            "supported" to BlacklistType.entries.map { it.name },
        )

    companion object {
        const val MAX_VALUE_LENGTH: Int = 256
        const val MAX_REASON_LENGTH: Int = 512

        /** Input characters kept when echoing or logging; an encoded log value can be up to 9× longer. */
        const val MAX_ECHOED_CHARS: Int = 256
        const val MAX_TTL_SECONDS: Long = 365L * 24 * 60 * 60
        private const val UNADDRESSABLE_CHARS = ";%?#\\\u2028\u2029"
        private const val TRUNCATED = "…(truncated)"
        private const val HEX_DIGITS = "0123456789ABCDEF"

        /**
         * Caller-supplied text reaches the AUDIT log, which is line-oriented and parsed downstream.
         * Control characters could forge whole records, and whitespace or `=` could forge fields
         * (`1.2.3.4 ok=true` placed before the real `ok=`), a format character (U+202E) could reorder
         * what a log viewer displays, and a quote or backslash could swallow the
         * fields after it in a logfmt parser. Those and `%` itself are percent-encoded as UTF-8, so the
         * logged value cannot forge or hide anything and RFC 3986 percent-decoding (not form decoding:
         * `+` stays `+`) gives back exactly what was stored: `abc==` logs as `abc%3D%3D`. A lone
         * surrogate (malformed UTF-16) is logged as U+FFFD. The management port has no caller
         * authentication — "the caller is trusted" is not an argument here.
         */
        internal fun forLog(raw: String): String {
            val encoded =
                buildString {
                    bounded(raw).codePoints().forEach { cp ->
                        val needsEncoding =
                            cp == '%'.code || cp == '='.code || cp == '"'.code || cp == '\\'.code ||
                                Character.isISOControl(cp) || Character.isWhitespace(cp) ||
                                Character.isSpaceChar(cp) || Character.getType(cp) == Character.FORMAT.toInt() ||
                                cp in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code
                        if (needsEncoding) {
                            val utf8Source = if (cp in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code) 0xFFFD else cp
                            String(Character.toChars(utf8Source))
                                .toByteArray(Charsets.UTF_8)
                                .forEach { byte ->
                                    val b = byte.toInt() and 0xFF
                                    append('%').append(HEX_DIGITS[b shr 4]).append(HEX_DIGITS[b and 0xF])
                                }
                        } else {
                            appendCodePoint(cp)
                        }
                    }
                }
            return if (raw.length > MAX_ECHOED_CHARS) encoded + TRUNCATED else encoded
        }

        /** Caller-supplied text echoed in a JSON response: only bounded, since JSON escapes the rest. */
        internal fun forResponse(raw: String): String =
            if (raw.length > MAX_ECHOED_CHARS) bounded(raw) + TRUNCATED else raw

        /** The first [MAX_ECHOED_CHARS] characters, without splitting a surrogate pair. */
        private fun bounded(raw: String): String {
            if (raw.length <= MAX_ECHOED_CHARS) return raw
            val end = if (raw[MAX_ECHOED_CHARS - 1].isHighSurrogate()) MAX_ECHOED_CHARS - 1 else MAX_ECHOED_CHARS
            return raw.substring(0, end)
        }
    }
}
