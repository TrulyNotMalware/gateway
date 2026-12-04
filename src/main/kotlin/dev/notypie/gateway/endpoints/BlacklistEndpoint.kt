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
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation
import org.springframework.boot.actuate.endpoint.annotation.Selector
import org.springframework.boot.actuate.endpoint.annotation.Selector.Match
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse.STATUS_BAD_REQUEST
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse.STATUS_OK
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse.STATUS_SERVICE_UNAVAILABLE
import org.springframework.boot.actuate.endpoint.web.annotation.WebEndpoint
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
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
 * ### Security
 * The management port carries **no authentication**. Its only protection is the NetworkPolicy,
 * so anything running in `monitoring` can reach a write operation here. The endpoint is
 * therefore **disabled by default** and must be turned on deliberately with
 * `app.config.blacklist.admin-enabled=true`, on top of adding `blacklist` to
 * `management.endpoints.web.exposure.include`. Turn it on only where the NetworkPolicy is
 * actually enforced (the CNI must support it — plain flannel does not).
 *
 * API keys are stored and shown only as `sha256:<digest>` (see [BlacklistService.displayValue]);
 * requests still name them by the key itself.
 *
 * ### Operations
 * ```
 * GET    /actuator/blacklist                        # counts + entries for every type
 * GET    /actuator/blacklist/{type}                 # entries of one type (IP | USER | API_KEY)
 * GET    /actuator/blacklist/{type}/{value}         # is this value blacklisted?
 * GET    /actuator/blacklist/{type}?value={value}   # the same, for any value
 * POST   /actuator/blacklist                        # {"type","value","reason","ttlSeconds","replace"}
 * DELETE /actuator/blacklist/{type}/{value}
 * DELETE /actuator/blacklist/{type}?value={value}
 * ```
 *
 * A rejected request answers 400, an `add` of a value that is already blacklisted 409 (unless the
 * body has `"replace": true`), and a store failure 503 — never 200 with an error body.
 *
 * `check` and `remove` take `/{type}/{value}` as ONE `Match.ALL_REMAINING` selector and split
 * it themselves. A value may legitimately contain `/` (a base64 API key), so the value needs a
 * catch-all; and the catch-all cannot follow a separate `{type}` selector, because Boot 4.2 fills
 * an `ALL_REMAINING` argument from the first variable segment of the pattern onwards
 * (`PathPattern.extractPathWithinPattern`) — with `/{type}/{*value}` the value arrived as
 * `IP/127.0.0.1`, so a lookup or delete never matched the stored key.
 *
 * The path form cannot carry every value: Boot drops empty segments (a leading `/`, `//`), and
 * Spring Security's firewall refuses `;`, an encoded `%`, a backslash and `.`/`..` segments in a
 * path. The `?value=` form carries any value [add] accepts.
 */
@Component
@WebEndpoint(id = "blacklist")
@ConditionalOnProperty(prefix = "app.config.blacklist", name = ["admin-enabled"], havingValue = "true")
class BlacklistEndpoint(
    private val blacklistService: BlacklistService,
    private val appConfig: AppConfig,
) {
    private val auditLogger = KotlinLogging.logger("AUDIT")
    private val logger = KotlinLogging.logger {}

    @ReadOperation
    fun listAll(): Mono<WebEndpointResponse<Map<String, Any>>> =
        mono {
            val sections = BlacklistType.entries.associateWith { listingFor(it) }
            WebEndpointResponse(
                sections.entries.associate { (type, section) -> type.name to section.body },
                if (sections.values.any { it.failed }) STATUS_SERVICE_UNAVAILABLE else STATUS_OK,
            )
        }

    /** Lists one type, or checks [value] when it is given (`?value=`). */
    @ReadOperation
    fun listType(
        @Selector type: String,
        value: String? = null,
    ): Mono<WebEndpointResponse<Map<String, Any>>> =
        respond(operation = "check") {
            val parsed = parseType(type) ?: return@respond unknownType(type)
            if (value != null) {
                return@respond queryValueError(value) ?: checkValue(type = parsed, raw = value)
            }
            val section = listingFor(parsed)
            WebEndpointResponse(
                section.body + ("type" to parsed.name),
                if (section.failed) STATUS_SERVICE_UNAVAILABLE else STATUS_OK,
            )
        }

    @ReadOperation
    fun check(
        @Selector(match = Match.ALL_REMAINING) path: Array<String>,
        value: String? = null,
    ): Mono<WebEndpointResponse<Map<String, Any>>> =
        respond(operation = "check") {
            value?.let(::queryValueError)?.let { return@respond it }
            val (rawType, raw) = targetOf(path = path, value = value) ?: return@respond badTarget()
            val parsed = parseType(rawType) ?: return@respond unknownType(rawType)
            checkValue(type = parsed, raw = raw)
        }

    /**
     * `ttlSeconds` null means no expiry — an entry that has to be removed by hand. Prefer a TTL
     * for anything automated so a false positive ages out on its own. Anything else must be within
     * `1..MAX_TTL_SECONDS`: Redis refuses a non-positive TTL while the in-memory store turned it
     * into a permanent entry, and a huge one overflowed the in-memory expiry into the past.
     *
     * An existing entry is never replaced silently: re-adding a permanent ban with a short TTL would
     * otherwise end it early. Without `replace: true` the answer is 409 with the existing entry.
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
        replace: Boolean? = null,
    ): Mono<WebEndpointResponse<Map<String, Any>>> =
        respond(operation = "add") {
            val parsed = parseType(type) ?: return@respond unknownType(type)
            // isBlank() alone lets through text of only zero-width or other invisible characters.
            if (isInvisible(value)) {
                return@respond badRequest("value must not be blank")
            }
            if (value.length > MAX_VALUE_LENGTH) {
                return@respond badRequest("value exceeds $MAX_VALUE_LENGTH characters")
            }
            if (!isStorable(value)) {
                return@respond badRequest("value must not contain a control character or a line or paragraph separator")
            }
            val target = normalize(parsed, value) ?: return@respond notAnIp(value)
            if ((reason?.length ?: 0) > MAX_REASON_LENGTH) {
                return@respond badRequest("reason exceeds $MAX_REASON_LENGTH characters")
            }
            if (ttlSeconds != null && ttlSeconds !in 1..MAX_TTL_SECONDS) {
                return@respond badRequest("ttlSeconds must be null (no expiry) or within 1..$MAX_TTL_SECONDS")
            }
            val stored = reason?.takeUnless { isInvisible(it) } ?: "manual"
            val shown = blacklistService.displayValue(type = parsed, value = target)
            val subject = "type=${parsed.name} value=${forLog(shown)}"
            val written = "$subject reason=${forLog(stored)} ttlSeconds=${ttlSeconds ?: "none"}"
            val base = mapOf("type" to parsed.name, "value" to shown, "reason" to stored)

            val added =
                store(subject) {
                    blacklistService.addIfAbsent(
                        type = parsed,
                        value = target,
                        reason = stored,
                        ttlSeconds = ttlSeconds,
                    )
                }
            if (added) {
                auditLogger.warn { "decision=BLACKLIST_ADD $written" }
                return@respond WebEndpointResponse(base + mapOf("added" to true, "replaced" to false), STATUS_OK)
            }

            val existing = store(subject) { blacklistService.find(type = parsed, value = target) }
            val existingFields = existing?.let { mapOf("existing" to it) }.orEmpty()
            if (replace != true) {
                auditLogger.warn {
                    "decision=BLACKLIST_ADD_REFUSED $written existingTtlSeconds=${existing?.ttlSeconds ?: "none"}"
                }
                return@respond WebEndpointResponse(
                    base + existingFields +
                        mapOf(
                            "added" to false,
                            "error" to "already blacklisted; send \"replace\": true to overwrite",
                        ),
                    HttpStatus.CONFLICT.value(),
                )
            }

            val replaced =
                store(subject) {
                    blacklistService.add(type = parsed, value = target, reason = stored, ttlSeconds = ttlSeconds)
                }
            auditLogger.warn {
                "decision=BLACKLIST_REPLACE $written previousReason=${forLog(existing?.reason ?: "none")} " +
                    "previousTtlSeconds=${existing?.ttlSeconds ?: "none"} ok=$replaced"
            }
            if (!replaced) {
                return@respond storeFailure(
                    operation = "add",
                    failure = StoreUnavailable(subject, IllegalStateException("the write was not acknowledged")),
                )
            }
            val previousFields = existing?.let { mapOf("previous" to it) }.orEmpty()
            WebEndpointResponse(base + previousFields + mapOf("added" to true, "replaced" to true), STATUS_OK)
        }

    @DeleteOperation
    fun remove(
        @Selector(match = Match.ALL_REMAINING) path: Array<String>,
        value: String? = null,
    ): Mono<WebEndpointResponse<Map<String, Any>>> =
        respond(operation = "remove") {
            value?.let(::queryValueError)?.let { return@respond it }
            val (rawType, raw) = targetOf(path = path, value = value) ?: return@respond badTarget()
            val parsed = parseType(rawType) ?: return@respond unknownType(rawType)
            val requested = blacklistService.displayValue(type = parsed, value = raw)
            val subject = "type=${parsed.name} value=${forLog(requested)}"
            // The value exactly as given is deleted first: before this endpoint, IP entries could only
            // be written into Redis by hand, so one may be in a form SecurityFilter never matched
            // (`2001:db8::1`, `10.0.0.0/8`, `unknown`) and must still be removable. Only when that key
            // is absent is the hostAddress form tried (`2001:db8::1` added through this endpoint).
            // Deleting both would let a junk key like `010.000.000.001` take the live `10.0.0.1`
            // entry with it.
            val normalized = normalize(parsed, raw)
            val removedKey =
                when {
                    store(subject) { blacklistService.remove(parsed, raw) } -> raw
                    normalized != null && normalized != raw &&
                        store(subject) { blacklistService.remove(parsed, normalized) } -> normalized
                    else -> null
                }
            val shown = blacklistService.displayValue(type = parsed, value = removedKey ?: normalized ?: raw)
            auditLogger.warn {
                "decision=BLACKLIST_REMOVE type=${parsed.name} value=${forLog(shown)} " +
                    "requested=${forLog(requested)} removed=${removedKey != null}"
            }
            WebEndpointResponse(
                mapOf("type" to parsed.name, "value" to shown, "removed" to (removedKey != null)),
                STATUS_OK,
            )
        }

    /** Answers whether SecurityFilter would block this value, so an IP is looked up only in hostAddress form. */
    private suspend fun checkValue(type: BlacklistType, raw: String): WebEndpointResponse<Map<String, Any>> {
        val target = normalize(type, raw) ?: return notAnIp(raw)
        val shown = blacklistService.displayValue(type = type, value = target)
        val blacklisted =
            store("type=${type.name} value=${forLog(shown)}") { blacklistService.isBlacklisted(type, target) }
        return WebEndpointResponse(
            mapOf("type" to type.name, "value" to shown, "blacklisted" to blacklisted),
            STATUS_OK,
        )
    }

    /**
     * A Redis outage must not render as an empty blacklist. `scanKeys` propagates its failure, so the
     * listing reports the error explicitly — an operator reading `count: 0` would otherwise conclude
     * nothing is blocked when the truth is that we cannot tell.
     */
    private suspend fun listingFor(type: BlacklistType): Section =
        try {
            val listing =
                store("type=${type.name}") { blacklistService.listing(type, appConfig.blacklist.adminListLimit) }
            Section(
                body =
                    mapOf(
                        "count" to listing.entries.size,
                        // A listing cut at the cap is a partial view; say so rather than letting the
                        // caller read `count` as a total.
                        "truncated" to listing.truncated,
                        "entries" to listing.entries,
                    ),
                failed = false,
            )
        } catch (e: StoreUnavailable) {
            Section(body = storeFailureBody(operation = "list", failure = e), failed = true)
        }

    /**
     * Runs a blacklist store call. Any failure becomes [StoreUnavailable], which [respond] turns into a
     * 503; nothing else does, so a bug elsewhere is not reported as an outage. A cancelled request
     * rethrows; a `CancellationException` raised as an error while the request is still live is a
     * failed call like any other (the policy SecurityFilter and the Redis module follow).
     */
    private suspend inline fun <T> store(subject: String, call: () -> T): T =
        try {
            call()
        } catch (e: IllegalArgumentException) {
            // A `require` in the service: a bug in this endpoint's validation, not an outage.
            throw e
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw StoreUnavailable(subject, e)
        } catch (e: Exception) {
            throw StoreUnavailable(subject, e)
        }

    private fun respond(
        operation: String,
        block: suspend () -> WebEndpointResponse<Map<String, Any>>,
    ): Mono<WebEndpointResponse<Map<String, Any>>> =
        mono {
            try {
                block()
            } catch (e: StoreUnavailable) {
                storeFailure(operation = operation, failure = e)
            }
        }

    private fun storeFailure(operation: String, failure: StoreUnavailable): WebEndpointResponse<Map<String, Any>> =
        WebEndpointResponse(storeFailureBody(operation = operation, failure = failure), STATUS_SERVICE_UNAVAILABLE)

    private fun storeFailureBody(operation: String, failure: StoreUnavailable): Map<String, Any> {
        val cause = failure.failure
        val detail = cause.message ?: cause::class.java.simpleName
        logger.warn(cause) { "blacklist $operation failed ${failure.subject}" }
        auditLogger.warn {
            "decision=BLACKLIST_STORE_FAILED operation=$operation ${failure.subject} error=${forLog(detail)}"
        }
        return mapOf(
            "error" to "blacklist store unavailable — $operation could not be completed",
            "detail" to forResponse(detail),
        )
    }

    /**
     * Whether [value] can be stored. Every stored value can be addressed again: with `?value=`, or,
     * for one with a space (which `?value=` refuses), through the path as `%20`.
     * Control characters and U+2028/U+2029 are refused: Spring Security's firewall rejects some of
     * them in a path, and a stored line break has no legitimate use in a blacklist key.
     */
    private fun isStorable(value: String): Boolean =
        value.none { it.isISOControl() || it == LINE_SEPARATOR || it == PARAGRAPH_SEPARATOR }

    /**
     * IP entries in `hostAddress` form (IPv6 uncompressed); null when an IP-typed value is not a
     * dotted-quad IPv4 or an IPv6 literal. `ofLiteral` does no DNS lookup, but it also accepts short
     * IPv4 forms (`127.1`, `12345` → `0.0.48.57`), so a user id posted as an IP by mistake would be
     * stored as a nonsense address; those are refused.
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

    /**
     * `[type, v1, v2, ...]` → `type` and the value rejoined with `/`, or `[type]` with `?value=`.
     * Null when there is no value, or one in both places.
     */
    private fun targetOf(path: Array<String>, value: String?): Pair<String, String>? =
        when {
            path.size == 1 && value != null -> path.first() to value
            path.size >= 2 && value == null -> path.first() to path.drop(1).joinToString("/")
            else -> null
        }

    private fun badTarget(): WebEndpointResponse<Map<String, Any>> =
        badRequest("expected exactly one value: /{type}/{value} or /{type}?value={value}")

    /**
     * WebFlux form-decodes a query value, so an unencoded `+` (common in base64 keys) arrives as a
     * space and would address a different value; for an API key the response shows only a digest, so
     * the operator could not tell. No IP or API key contains a space; a user id that does can still be
     * addressed through the path (`%20`).
     */
    private fun queryValueError(value: String): WebEndpointResponse<Map<String, Any>>? =
        when {
            isInvisible(value) -> badRequest("value must not be blank")
            ' ' in value -> badRequest("?value= must not contain a space; send '+' as %2B")
            else -> null
        }

    private fun notAnIp(raw: String): WebEndpointResponse<Map<String, Any>> =
        badRequest("'${forResponse(raw)}' is not an IP address literal")

    private fun parseType(raw: String): BlacklistType? =
        BlacklistType.entries.firstOrNull {
            it.name.equals(raw, ignoreCase = true)
        }

    private fun unknownType(raw: String): WebEndpointResponse<Map<String, Any>> =
        WebEndpointResponse(
            mapOf(
                "error" to "unknown blacklist type '${forResponse(raw)}'",
                "supported" to BlacklistType.entries.map { it.name },
            ),
            STATUS_BAD_REQUEST,
        )

    private fun badRequest(error: String): WebEndpointResponse<Map<String, Any>> =
        WebEndpointResponse(mapOf("error" to error), STATUS_BAD_REQUEST)

    /** One type's part of a listing; [failed] decides the status of the whole response. */
    private class Section(
        val body: Map<String, Any>,
        val failed: Boolean,
    )

    /** A blacklist store call failed; [subject] is already encoded for the audit log. */
    private class StoreUnavailable(
        val subject: String,
        val failure: Exception,
    ) : RuntimeException(failure)

    companion object {
        const val MAX_VALUE_LENGTH: Int = 256
        const val MAX_REASON_LENGTH: Int = 512

        /** Input characters kept when echoing or logging; an encoded log value can be up to 9× longer. */
        const val MAX_ECHOED_CHARS: Int = 256
        const val MAX_TTL_SECONDS: Long = 365L * 24 * 60 * 60
        private const val LINE_SEPARATOR = '\u2028'
        private const val PARAGRAPH_SEPARATOR = '\u2029'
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
