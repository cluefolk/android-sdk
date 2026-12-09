package com.cluefolk.sdk

import org.json.JSONObject
import java.util.UUID

/** Buffered game values belong to an account even after its credential expires or is revoked. */
internal class AccountData {
    private var owner: Session? = null
    var storageRevision: String = UUID.randomUUID().toString()
        private set
    var context = JSONObject()
    var attributes = JSONObject()
    val unset = mutableSetOf<String>()
    var batch: Pair<String, JSONObject>? = null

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
