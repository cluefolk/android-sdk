package com.cluefolk.sdk

/** A durable move, or deletion when target is null, bound to complete account namespaces. */
internal data class StorageTransfer(val source: String, val target: String?)

internal class StorageTransfers(
    private val read: () -> List<StorageTransfer>,
    private val write: (List<StorageTransfer>) -> Unit,
) {
    fun enqueue(source: String, target: String) = synchronized(lock) {
        if (source == target) return@synchronized
        val work = StorageTransfer(source, target)
        val pending = read()
        if (work !in pending) write(pending + work)
    }

    /** Logout cancels pending moves and persists deletions of this account and its merged sources. */
    fun purge(namespace: String) = synchronized(lock) {
        val pending = read()
        val removed = mutableSetOf(namespace)
        do {
            val size = removed.size
            pending.filter { it.target in removed }.forEach { removed.add(it.source) }
        } while (removed.size != size)
        write(pending.filter { it.source !in removed && it.target !in removed } +
            removed.sorted().map { StorageTransfer(it, null) })
    }

    /** Called on storageIO. A failed operation or acknowledgement remains for the next attempt. */
    fun finish(perform: (StorageTransfer) -> Unit) {
        for (work in synchronized(lock) { read() }) {
            if (!synchronized(lock) { work in read() }) continue
            perform(work)
            synchronized(lock) { write(read().filter { it != work }) }
        }
    }

    companion object {
        // Instances may outlive shutdown or be recreated while earlier I/O is finishing.
        private val lock = Any()
    }
}
