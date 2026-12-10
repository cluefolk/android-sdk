package com.cluefolk.sdk

import org.json.JSONObject
import java.util.UUID

/** Buffered game values belong to an account even after its credential expires or is revoked. */
internal class AccountData {
    companion object {
        const val MAX_ATTRIBUTE_KEYS = 64
        const val MAX_ATTRIBUTE_BYTES = 15_000
    }

    private var owner: Session? = null
    var storageRevision: String = UUID.randomUUID().toString()
        private set
    var context = JSONObject()
    var attributes = JSONObject()
    val unset = mutableSetOf<String>()
    var batch: Pair<String, JSONObject>? = null

    fun stageAttributes(incoming: JSONObject): Boolean {
        val merged = JSONObject(attributes.toString())
        val names = incoming.keys().asSequence().toSet()
        names.forEach { merged.put(it, incoming.get(it)) }
        val pendingKeys = merged.keys().asSequence().toSet() + unset
        if (pendingKeys.size > MAX_ATTRIBUTE_KEYS ||
            merged.toString().toByteArray(Charsets.UTF_8).size > MAX_ATTRIBUTE_BYTES
        ) return false
        attributes = merged
        unset.removeAll(names)
        return true
    }

    fun stageUnset(keys: Set<String>): Boolean {
        if ((unset + keys + attributes.keys().asSequence().toSet()).size > MAX_ATTRIBUTE_KEYS) return false
        keys.forEach { attributes.remove(it) }
        unset.addAll(keys)
        return true
    }

    fun adopt(next: Session, mergeSources: Collection<String>): Boolean {
        val previous = owner
        val keep = previous == null || previous.keepsAccountData(next, previous.playerId in mergeSources)
        if (!keep) clearValues()
        if (previous == null || previous.playerId != next.playerId || previous.externalUserId != next.externalUserId) {
            storageRevision = UUID.randomUUID().toString()
        }
        owner = next
        return keep
    }

    fun reset() {
        owner = null
        storageRevision = UUID.randomUUID().toString()
        clearValues()
    }

    private fun clearValues() {
        context = JSONObject()
        attributes = JSONObject()
        unset.clear()
        batch = null
    }
}
