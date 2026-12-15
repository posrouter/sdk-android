package com.posrouter.core.lensing

import com.posrouter.POSRouterCallback
import com.posrouter.PaymentResult
import com.posrouter.WireRefundRequest
import java.util.concurrent.ConcurrentHashMap

internal object RefundAttemptRegistry {
    private data class PendingRefund(
        val wire: WireRefundRequest,
        val callback: POSRouterCallback,
        val seq: Long
    )

    private val sequence = java.util.concurrent.atomic.AtomicLong()
    private val attempts = ConcurrentHashMap<String, PendingRefund>()

    private fun storageKey(wire: WireRefundRequest): String =
        PaymentAttemptKey(wire.terminalId, wire.orderId, wire.attemptId).storageKey()

    fun store(wire: WireRefundRequest, callback: POSRouterCallback) {
        attempts[storageKey(wire)] = PendingRefund(wire, callback, sequence.incrementAndGet())
    }

    /**
     * The latest refund of this order still waiting for a result. The acquirer's refund deeplink carries no
     * attemptId, so its answer belongs to this one — not to a constant "<orderId>#refund" key, under which the
     * second (partial) refund of an order was dropped by [PaymentResultLedger] as a duplicate of the first.
     */
    fun lookupOpenByOrder(terminalId: String, orderId: String): WireRefundRequest? =
        attempts.values.filter { it.wire.terminalId == terminalId && it.wire.orderId == orderId }
            .maxByOrNull { it.seq }?.wire

    fun lookup(terminalId: String, orderId: String, attemptId: String): WireRefundRequest? =
        attempts[PaymentAttemptKey(terminalId, orderId, attemptId).storageKey()]?.wire

    fun deliverCallback(result: PaymentResult): Boolean {
        val orderId = result.orderId ?: return false
        val attemptId = result.attemptId ?: return false
        val key = PaymentAttemptKey(result.terminalId, orderId, attemptId).storageKey()
        val pending = attempts.remove(key) ?: return false
        pending.callback.onResult(result)
        return true
    }

    fun close(wire: WireRefundRequest) {
        attempts.remove(storageKey(wire))
    }
}
