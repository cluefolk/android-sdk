package com.cluefolk.sdk

import java.security.SecureRandom
import java.util.Random
import org.json.JSONObject

internal fun parseUnreadCount(value: Any?): Int {
    val number = value as? Number ?: throw IllegalArgumentException("Expected a numeric unread count")
    val count = number.toString().toBigDecimal().intValueExact()
    require(count >= 0) { "Unread count cannot be negative" }
    return count
}

/** A partial snapshot cannot seed the message cache. The WebView loads those messages on demand. */
internal fun completeHistory(page: JSONObject?): JSONObject? {
    if (page == null || page.opt("nextCursor") != "") return null
    for (field in listOf("conversations", "messages")) {
        val rows = page.optJSONArray(field) ?: return null
        if ((0 until rows.length()).any { rows.optJSONObject(it) == null }) return null
    }
    return page
}

internal data class Session(
    val token: String,
    val expires: Long,
    val playerId: String,
    val kind: String,
    val externalUserId: String?,
    val claimedExternalId: String,
) {
    init {
        require(token.isNotEmpty() && playerId.isNotEmpty())
        require(kind == "anonymous" || (kind == "verified" && !externalUserId.isNullOrEmpty()))
    }

    /** A session the SDK uses as is; one closer than 30 seconds to expiry is replaced first. */
    fun usable(now: Long): Boolean = expires > now + 30_000

    /** Only the same player or an anonymous merge keeps the game's pending account values. */
    fun keepsAccountData(next: Session, merged: Boolean): Boolean =
        kind == "anonymous" && merged || playerId == next.playerId && externalUserId == next.externalUserId

    fun player(): JSONObject = JSONObject().put("kind", kind)
        .put("externalUserId", externalUserId ?: JSONObject.NULL).put("claimedExternalId", claimedExternalId)

    fun toJSON(): JSONObject = JSONObject().put("sessionToken", token).put("expires", expires)
        .put("playerId", playerId).put("playerKind", kind)
        .put("externalUserId", externalUserId ?: JSONObject.NULL).put("claimedExternalId", claimedExternalId)

    companion object {
        /** Reads a server session response or a stored session; [expires] is in epoch milliseconds. */
        fun parse(json: JSONObject, expires: Long) = Session(
            json.getString("sessionToken"), expires, json.getString("playerId"), json.getString("playerKind"),
            if (json.isNull("externalUserId")) null else json.getString("externalUserId"),
            json.optString("claimedExternalId"),
        )
    }
}

/** Reads the game identity token (a JWT) on the device; only the server verifies it. */
internal object IdentityToken {
    /** The token's `sub` (the game's player ID), or null when the payload cannot be read. */
    fun subject(token: String): String? = runCatching {
        val parts = token.split('.')
        require(parts.size == 3)
        val payload = JSONObject(String(Base64Url.decode(parts[1]), Charsets.UTF_8))
        (payload.opt("sub") as? String)?.takeIf { it.isNotEmpty() && it.length <= 256 }
    }.getOrNull()

    /**
     * True when [current] is a usable verified session for the token's subject, so signing in
     * again needs no request. An unreadable token never matches.
     */
    fun alreadySignedIn(current: Session?, subject: String?, now: Long): Boolean =
        subject != null && current != null && current.usable(now) &&
            current.kind == "verified" && current.externalUserId == subject
}

/** Unpadded base64url (RFC 4648 §5); android.util.Base64 is unavailable in JVM tests and java.util.Base64 needs API 26. */
internal object Base64Url {
    const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encode(bytes: ByteArray): String {
        val output = StringBuilder((bytes.size * 4 + 2) / 3)
        for (start in bytes.indices step 3) {
            var chunk = 0
            for (offset in 0..2) chunk = chunk shl 8 or (bytes.getOrElse(start + offset) { 0 }.toInt() and 255)
            for (index in 0 until minOf(4, bytes.size - start + 1)) output.append(ALPHABET[chunk shr 18 - 6 * index and 63])
        }
        return output.toString()
    }

    /** Throws IllegalArgumentException for padding, other characters or an impossible length. */
    fun decode(value: String): ByteArray {
        require(value.length % 4 != 1)
        val output = ByteArray(value.length * 3 / 4)
        var buffer = 0
        var bits = 0
        var size = 0
        for (char in value) {
            val digit = ALPHABET.indexOf(char)
            require(digit >= 0)
            buffer = buffer shl 6 or digit
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output[size++] = (buffer shr bits and 255).toByte()
            }
        }
        return output
    }
}

/** Per-install anonymous credential: 32 random bytes, base64url without padding. */
internal object InstallSecret {
    fun generate(random: Random = SecureRandom()): String = Base64Url.encode(ByteArray(32).also(random::nextBytes))

    fun valid(value: String): Boolean = value.length == 43 && value.all { it in Base64Url.ALPHABET }
}
