// Generated from bridge.schema.json, the Cluefolk bridge contract (sha256 607c626991002d8181d11f4cd5aa9ea94e052b6148ed28e9e7d343f239107bb4). Do not edit.
package com.cluefolk.sdk

internal object BridgeProtocol {
    const val PROTOCOL = "cluefolk"
    const val VERSION = 3
    const val SCHEMA_SHA256 = "607c626991002d8181d11f4cd5aa9ea94e052b6148ed28e9e7d343f239107bb4"
    const val NATIVE_READY = "native.ready"
    const val NATIVE_AUTH_REQUIRED = "native.authRequired"
    const val NATIVE_CLOSE = "native.close"
    const val NATIVE_UNREAD_COUNT_CHANGED = "native.unreadCountChanged"
    const val NATIVE_HISTORY_PAGE = "native.historyPage"
    const val NATIVE_CONVERSATION_CREATED = "native.conversationCreated"
    const val NATIVE_CONVERSATION_STATUS_CHANGED = "native.conversationStatusChanged"
    const val NATIVE_MESSAGE_SENT = "native.messageSent"
    const val NATIVE_OPEN_URL = "native.openUrl"
    const val NATIVE_DRAFT_GET = "native.draftGet"
    const val NATIVE_DRAFT_PUT = "native.draftPut"
    const val NATIVE_IMAGE_PUT = "native.imagePut"
    const val NATIVE_IMAGE_GET = "native.imageGet"
    const val SDK_BOOTSTRAP = "sdk.bootstrap"
    const val SDK_ACK = "sdk.ack"
    const val SDK_ERROR = "sdk.error"
    val NATIVE_REQUESTS = setOf("native.ready", "native.authRequired", "native.close", "native.unreadCountChanged", "native.historyPage", "native.conversationCreated", "native.conversationStatusChanged", "native.messageSent", "native.openUrl", "native.draftGet", "native.draftPut", "native.imagePut", "native.imageGet")
    val CONVERSATION_STATUSES = setOf("new", "active", "awaiting_confirmation", "resolved")
    val NAVIGATION_SCREENS = setOf("home", "chat")
}
