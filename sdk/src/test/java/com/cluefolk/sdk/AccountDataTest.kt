package com.cluefolk.sdk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccountDataTest {
    private val alice = Session("alice-token", 123_456, "alice-player", "verified", "alice", "")
    private val bob = Session("bob-token", 123_456, "bob-player", "verified", "bob", "")
    private val guest = Session("guest-token", 123_456, "guest-player", "anonymous", null, "alice")

    private fun buffer(data: AccountData) {
        data.context.put("accountNote", "Alice only")
        data.attributes.put("level", 99)
        data.unset.add("oldValue")
        data.batch = "/players/me/attributes" to JSONObject().put("batchId", "pending-alice")
    }

    private fun assertBuffered(data: AccountData) {
        assertEquals("Alice only", data.context.getString("accountNote"))
        assertEquals(99, data.attributes.getInt("level"))
        assertEquals(setOf("oldValue"), data.unset)
        assertEquals("pending-alice", data.batch!!.second.getString("batchId"))
    }

    private fun assertEmpty(data: AccountData) {
        assertEquals(0, data.context.length())
        assertEquals(0, data.attributes.length())
        assertTrue(data.unset.isEmpty())
        assertNull(data.batch)
    }

    @Test fun valuesSuppliedBeforeTheFirstSessionAreKept() {
        val data = AccountData()
        buffer(data)
        data.adopt(alice, emptyList())
        assertBuffered(data)
    }

    @Test fun renewalForTheSameAccountKeepsPendingValues() {
        val data = AccountData()
        data.adopt(alice, emptyList())
        buffer(data)
        data.adopt(alice.copy(token = "renewed", expires = 999_999), emptyList())
        assertBuffered(data)
    }

    @Test fun aConfirmedAnonymousMergeKeepsPendingValues() {
        val data = AccountData()
        data.adopt(guest, emptyList())
        buffer(data)
        data.adopt(alice, listOf(guest.playerId))
        assertBuffered(data)
    }

    @Test fun aVerifiedSessionWithoutTheGuestMergeDiscardsAllPendingValues() {
        val data = AccountData()
        data.adopt(guest, emptyList())
        buffer(data)
        data.adopt(bob, emptyList())
        assertEmpty(data)
    }

    @Test fun switchingVerifiedPlayersDiscardsValuesEvenWithAnUnrelatedReceipt() {
        val data = AccountData()
        data.adopt(alice, emptyList())
        buffer(data)
        data.adopt(bob, listOf(alice.playerId, guest.playerId))
        assertEmpty(data)
    }

    @Test fun anonymousFallbackHasItsOwnAccountValues() {
        val data = AccountData()
        data.adopt(alice, emptyList())
        buffer(data)
        data.adopt(guest, emptyList())
        assertEmpty(data)
    }

    @Test fun resetForgetsBothTheOwnerAndItsValues() {
        val data = AccountData()
        data.adopt(alice, emptyList())
        buffer(data)
        data.reset()
        assertEmpty(data)
        buffer(data)
        data.adopt(bob, emptyList())
        assertBuffered(data)
    }

    @Test fun tokenRenewalPreservesTheStorageRevision() {
        val data = AccountData()
        data.adopt(alice, emptyList())
        val revision = data.storageRevision
        assertTrue(data.adopt(alice.copy(token = "renewed"), emptyList()))
        assertEquals(revision, data.storageRevision)
    }

    @Test fun changingTheStorageNamespaceInvalidatesEarlierResponses() {
        val data = AccountData()
        data.adopt(guest, emptyList())
        val guestRevision = data.storageRevision
        assertTrue(data.adopt(alice, listOf(guest.playerId)))
        assertNotEquals(guestRevision, data.storageRevision)
        val aliceRevision = data.storageRevision
        assertFalse(data.adopt(bob, emptyList()))
        assertNotEquals(aliceRevision, data.storageRevision)
        val bobRevision = data.storageRevision
        data.reset()
        assertNotEquals(bobRevision, data.storageRevision)
    }

    @Test fun assigningAttributesSharesTheKeyBudgetWithPendingRemovals() {
        val data = AccountData()
        val keys = (1..64).map { "field$it" }.toSet()
        assertTrue(data.stageUnset(keys))

        assertFalse(data.stageAttributes(JSONObject().put("newField", 1)))
        assertEquals(0, data.attributes.length())
        assertEquals(keys, data.unset)

        assertTrue(data.stageAttributes(JSONObject().put("field1", 1)))
        assertEquals(1, data.attributes.getInt("field1"))
        assertEquals(keys - "field1", data.unset)
    }
}
