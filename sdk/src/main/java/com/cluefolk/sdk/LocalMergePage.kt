package com.cluefolk.sdk

import org.json.JSONObject

/** A page of confirmed local sources, scoped by the native credential to this install/account. */
internal class LocalMergePage(response: JSONObject) {
    val sources: List<String>
    val next: String

    init {
        val values = response.getJSONArray("sources")
        require(values.length() <= 100)
        sources = (0 until values.length()).map { values.getString(it) }
        require(sources.distinct().size == sources.size && sources.all { id.matches(it) })
        next = response.getString("nextCursor")
        require(next.isEmpty() || next == sources.lastOrNull())
    }

    companion object {
        private val id = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
