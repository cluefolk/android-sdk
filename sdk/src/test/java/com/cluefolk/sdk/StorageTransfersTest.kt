package com.cluefolk.sdk

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StorageTransfersTest {
    private var saved = emptyList<StorageTransfer>()
    private var failWrite = false
    private fun queue() = StorageTransfers({ saved.toList() }, {
        if (failWrite) throw IOException("Journal unavailable")
        saved = it.toList()
    })

    @Test fun failedSecondStoreSurvivesRestart() {
        val first = queue()
        first.enqueue("anonymous", "verified")
        var draftsMoved = 0
        assertThrows(IOException::class.java) {
            first.finish { draftsMoved++; throw IOException("Images unavailable") }
        }
        val resumed = mutableListOf<StorageTransfer>()
        queue().finish { resumed.add(it); draftsMoved++ }
        assertEquals(listOf(StorageTransfer("anonymous", "verified")), resumed)
        assertEquals(2, draftsMoved)
        assertEquals(emptyList<StorageTransfer>(), saved)
    }

    @Test fun failedAcknowledgementRetriesAndKeepsAnotherMove() {
        val transfers = queue()
        transfers.enqueue("a", "b")
        assertThrows(IOException::class.java) { transfers.finish { failWrite = true } }
        failWrite = false
        queue().finish { transfers.enqueue("x", "y") }
        assertEquals(listOf(StorageTransfer("x", "y")), saved)
        queue().finish {}
        assertEquals(emptyList<StorageTransfer>(), saved)
    }

    @Test fun logoutDuringAMoveKeepsDurableScopedDeletions() {
        val transfers = queue()
        transfers.enqueue("anonymous", "verified")
        transfers.enqueue("other-anonymous", "other-verified")
        transfers.finish { if (it.target == "verified") transfers.purge("verified") }
        assertEquals(listOf(StorageTransfer("anonymous", null), StorageTransfer("verified", null)), saved)
        queue().finish {}
        assertEquals(emptyList<StorageTransfer>(), saved)
    }

    @Test fun unreadableJournalIsNeverOverwritten() {
        var writes = 0
        val transfers = StorageTransfers({ throw IOException("Unreadable") }, { writes++ })
        assertThrows(IOException::class.java) { transfers.enqueue("a", "b") }
        assertThrows(IOException::class.java) { transfers.purge("b") }
        assertEquals(0, writes)
    }
}
