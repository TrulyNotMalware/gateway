package dev.notypie.gateway.service

import java.security.MessageDigest
import java.util.HexFormat

/**
 * Redis keys and logs carry this digest instead of the API key itself: Redisson logs the key of a
 * failed command, and the blacklist admin listing returns key suffixes. Unsalted SHA-256 is enough
 * for a high-entropy key; it is not a password hash.
 */
internal fun apiKeyDigest(apiKey: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray(Charsets.UTF_8)))
