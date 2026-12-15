package com.posrouter.core.lensing

/**
 * Payment / refund results waiting to reach the initiator.
 *
 * A result has exactly one NATS delivery; the initiator is blocked on it. The connection can be down at that very
 * moment (returning from an acquirer app after a minute in the background tears it down and rebuilds it), and a
 * result published then used to vanish silently: the CRM had it, the POS waited out its timeout (SOHO 2026-12-15,
 * EZY1797299279705). An entry leaves the outbox only once [Sender.send] reports it went out. Re-sending is safe: the
 * initiator's [PaymentResultLedger] drops a repeat.
 */
internal class ResultOutbox(
    private val now: () -> Long = System::currentTimeMillis
) {
    fun interface Sender {
        /** True once the server has confirmed receiving everything published so far. */
        fun send(subject: String, payload: String): Boolean
    }

    private data class Entry(val subject: String, val payload: String, val queuedAt: Long)

    private val entries = ArrayDeque<Entry>()
    private val flushLock = Any()

    fun add(subject: String, payload: String) {
        synchronized(entries) {
            entries.addLast(Entry(subject, payload, now()))
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
    }

    fun size(): Int = synchronized(entries) { entries.size }

    /** Sends in order; stops at the first failure and keeps that entry and the rest. Returns how many went out. */
    fun flush(sender: Sender): Int = synchronized(flushLock) {
        var sent = 0
        while (true) {
            val entry = synchronized(entries) {
                while (entries.firstOrNull()?.let { now() - it.queuedAt > TTL_MS } == true) entries.removeFirst()
                entries.firstOrNull()
            } ?: break
            if (!sender.send(entry.subject, entry.payload)) break
            synchronized(entries) { entries.remove(entry) }
            sent++
        }
        sent
    }

    companion object {
        /** Same window as the initiator's ledger: past it a repeat could no longer be recognised as one. */
        const val TTL_MS = 30 * 60 * 1000L
        const val MAX_ENTRIES = 200
    }
}
