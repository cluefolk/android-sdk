package com.cluefolk.sdk

import java.net.URI
import org.json.JSONObject

/** Pure bridge v3 envelopes and payloads; see bridge.schema.json in the test resources. */
internal object BridgeMessages {
    class Request(val id: String, val type: String, val payload: JSONObject)

    /** native.imagePut carries [data] (base64 of a JPEG preview); native.imageGet does not. */
    class ImageRequest(val id: String, val data: String?)

    const val IMAGE_DATA_MAX_LENGTH = 120_000
    val IMAGE_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    val BASE64 = Regex("[A-Za-z0-9+/]+=*")
    val CATEGORY = Regex("[a-z][a-z0-9_]{0,49}")
    const val MESSAGE_MAX_LENGTH = 2000
    const val URL_MAX_LENGTH = 2048
    val URL_START = Regex("^https?://")

    private val envelopeKeys = setOf("protocol", "version", "requestId", "type", "payload")
    private val cursor = Regex("[0-9]{1,20}:[0-9]{1,19}")

    fun parse(raw: String): Request {
        val envelope = JSONObject(raw)
        require(envelope.keys().asSequence().toSet() == envelopeKeys &&
            envelope.getString("protocol") == BridgeProtocol.PROTOCOL && envelope.get("version") == BridgeProtocol.VERSION)
        val id = envelope.get("requestId") as? String
        require(id != null && id.length in 1..128)
        val type = envelope.get("type") as? String
        val payload = envelope.get("payload") as? JSONObject
        require(type != null && payload != null)
        if (type in BridgeProtocol.NATIVE_REQUESTS) validatePayload(type, payload)
        return Request(id, type, payload)
    }

    /** A correlation ID for a schema-error reply, when the malformed envelope still has one. */
    fun requestId(raw: String): String? = runCatching {
        (JSONObject(raw).opt("requestId") as? String)?.takeIf { it.length in 1..128 }
    }.getOrNull()

    private fun validatePayload(type: String, payload: JSONObject) {
        val keys = payload.keys().asSequence().toSet()
        fun exact(expected: Set<String>) = require(keys == expected)
        fun string(name: String): String {
            val value = payload.get(name) as? String
            require(value != null && value.length in 1..128)
            return value
        }
        fun nonNegativeInteger(name: String) {
            val value = payload.get(name) as? Number
            val number = value?.toDouble()
            require(number != null && number.isFinite() && number >= 0 && number <= Int.MAX_VALUE && number % 1.0 == 0.0)
        }
        when (type) {
            BridgeProtocol.NATIVE_READY, BridgeProtocol.NATIVE_AUTH_REQUIRED, BridgeProtocol.NATIVE_CLOSE -> exact(emptySet())
            BridgeProtocol.NATIVE_UNREAD_COUNT_CHANGED -> {
                exact(setOf("count"))
                nonNegativeInteger("count")
            }
            BridgeProtocol.NATIVE_HISTORY_PAGE -> {
                exact(setOf("syncId", "index"))
                string("syncId")
                nonNegativeInteger("index")
            }
            BridgeProtocol.NATIVE_CONVERSATION_CREATED -> {
                exact(setOf("conversationId"))
                string("conversationId")
            }
            BridgeProtocol.NATIVE_CONVERSATION_STATUS_CHANGED -> {
                exact(setOf("conversationId", "status"))
                string("conversationId")
                val status = payload.get("status") as? String
                require(status != null && status in BridgeProtocol.CONVERSATION_STATUSES)
            }
            BridgeProtocol.NATIVE_MESSAGE_SENT -> {
                exact(setOf("conversationId", "messageId"))
                string("conversationId")
                string("messageId")
            }
            BridgeProtocol.NATIVE_DRAFT_GET -> {
                exact(setOf("key"))
                string("key")
            }
            BridgeProtocol.NATIVE_DRAFT_PUT -> {
                exact(setOf("key", "content"))
                string("key")
                require(payload.get("content") is JSONObject || payload.get("content") == JSONObject.NULL)
            }
            BridgeProtocol.NATIVE_IMAGE_PUT, BridgeProtocol.NATIVE_IMAGE_GET -> image(type, payload)
            BridgeProtocol.NATIVE_OPEN_URL -> externalUrl(payload)
        }
    }

    fun reply(requestId: String, type: String, payload: JSONObject): String =
        JSONObject().put("protocol", BridgeProtocol.PROTOCOL).put("version", BridgeProtocol.VERSION)
            .put("requestId", requestId).put("type", type).put("payload", payload).toString()

    fun image(type: String, payload: JSONObject): ImageRequest {
        val put = type == BridgeProtocol.NATIVE_IMAGE_PUT
        require(put || type == BridgeProtocol.NATIVE_IMAGE_GET)
        require(payload.keys().asSequence().toSet() == if (put) setOf("id", "data") else setOf("id"))
        val id = payload.get("id") as? String
        require(id != null && IMAGE_ID.matches(id))
        if (!put) return ImageRequest(id, null)
        val data = payload.get("data") as? String
        require(data != null && data.length <= IMAGE_DATA_MAX_LENGTH && BASE64.matches(data))
        return ImageRequest(id, data)
    }

    /**
     * The link of native.openUrl: an http or https URL with a host and no user info, at most
     * 2048 characters. Anything else (javascript:, intent:, file:, market: ...) is rejected.
     */
    fun externalUrl(payload: JSONObject): String {
        require(payload.keys().asSequence().toSet() == setOf("url"))
        val url = payload.get("url") as? String
        require(url != null && url.length <= URL_MAX_LENGTH && URL_START.containsMatchIn(url))
        val parsed = runCatching { URI(url) }.getOrNull()
        require(parsed != null && parsed.scheme in setOf("http", "https"))
        val authority = parsed.rawAuthority
        require(!authority.isNullOrEmpty() && '@' !in authority)
        return url
    }

    fun validCategory(value: String): Boolean = CATEGORY.matches(value)

    fun validMessage(value: String): Boolean = value.length <= MESSAGE_MAX_LENGTH

    /** sdk.bootstrap navigation; [category] and [message] are left out when null or empty. */
    fun navigation(screen: String, category: String? = null, message: String? = null): JSONObject {
        require(screen in BridgeProtocol.NAVIGATION_SCREENS)
        val value = JSONObject().put("screen", screen)
        if (!category.isNullOrEmpty()) value.put("category", category.also { require(validCategory(it)) })
        if (!message.isNullOrEmpty()) value.put("message", message.also { require(validMessage(it)) })
        return value
    }

    fun eventCursor(value: Any?): String? = (value as? String)?.takeIf { cursor.matches(it) }

    fun bootstrap(
        code: String,
        apiBaseUrl: String,
        context: JSONObject,
        appearance: JSONObject?,
        logo: String?,
        language: String,
        navigation: JSONObject,
        unreadCount: Int?,
        eventCursor: String?,
        historySyncId: String,
        historyPageCount: Int,
        session: Session,
    ): JSONObject {
        require(code.isNotEmpty())
        val payload = JSONObject().put("code", code).put("apiBaseUrl", apiBaseUrl).put("context", context)
            .put("appearance", appearance ?: JSONObject.NULL).put("logo", logo ?: JSONObject.NULL).put("language", language).put("navigation", navigation)
            .put("unreadCount", unreadCount ?: JSONObject.NULL).put("historySyncId", historySyncId)
            .put("historyPageCount", historyPageCount).put("player", session.player())
        if (eventCursor != null) payload.put("eventCursor", eventCursor)
        return payload
    }
}
