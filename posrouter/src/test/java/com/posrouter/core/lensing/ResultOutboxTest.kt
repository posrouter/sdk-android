package com.posrouter.core.lensing

import org.junit.Assert.assertEquals
import org.junit.Test

class ResultOutboxTest {
    private var clock = 1_000L
    private val outbox = ResultOutbox { clock }
    private val sent = mutableListOf<String>()

    @Test fun `result queued while disconnected goes out after reconnect`() {
        outbox.add("s", "declined")
        assertEquals(0, outbox.flush { _, _ -> false })
        assertEquals(1, outbox.size())
        assertEquals(1, outbox.flush { _, p -> sent.add(p) })
        assertEquals(listOf("declined"), sent)
        assertEquals(0, outbox.size())
    }

    @Test fun `stops at first failure and keeps order`() {
        listOf("a", "b", "c").forEach { outbox.add("s", it) }
        outbox.flush { _, p -> if (p == "b") false else sent.add(p) }
        assertEquals(listOf("a"), sent)
        outbox.flush { _, p -> sent.add(p) }
        assertEquals(listOf("a", "b", "c"), sent)
    }

    @Test fun `sent result is not sent again`() {
        outbox.add("s", "a")
        outbox.flush { _, p -> sent.add(p) }
        outbox.flush { _, p -> sent.add(p) }
        assertEquals(listOf("a"), sent)
    }

    @Test fun `stale result is dropped`() {
        outbox.add("s", "old")
        clock += ResultOutbox.TTL_MS + 1
        assertEquals(0, outbox.flush { _, p -> sent.add(p) })
        assertEquals(0, outbox.size())
    }
}
