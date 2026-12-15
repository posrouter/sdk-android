package com.posrouter.core.lensing

import com.posrouter.POSRouterCallback
import com.posrouter.POSRouterError
import com.posrouter.PaymentResult
import com.posrouter.PaymentStatus
import com.posrouter.WireRefundRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefundAttemptRegistryTest {
    private val got = mutableListOf<PaymentResult>()
    private val cb = object : POSRouterCallback {
        override fun onResult(result: PaymentResult) { got.add(result) }
        override fun onError(error: POSRouterError) = Unit
    }
    private fun wire(order: String, attempt: String, amount: Long) = WireRefundRequest(
        terminalId = "TID001", orderId = order, amount = amount, currency = "NZD", targetPackageName = "p",
        targetScheme = "s", acquirerCode = "SUPY", merchantId = "M", attemptId = attempt, attemptCode = "x"
    )
    private fun approved(order: String, attempt: String, amount: Long) = PaymentResult(
        terminalId = "TID001", orderId = order, attemptId = attempt, status = PaymentStatus.APPROVED,
        transactionId = "T$amount", amount = amount, currency = "NZD", message = null
    )
    /** What the acquirer callback path does with an answer that names only the order. */
    private fun answer(order: String, amount: Long): Boolean {
        val attempt = RefundAttemptRegistry.lookupOpenByOrder("TID001", order)?.attemptId
            ?: RefundAttemptIdResolver.defaultAttemptId(order)
        val r = approved(order, attempt, amount)
        return PaymentResultLedger.markIfFirst(r) && RefundAttemptRegistry.deliverCallback(r)
    }

    @Test
    fun constantAttemptIdLosesTheSecondRefund() { // the bug
        val id = RefundAttemptIdResolver.defaultAttemptId("R1")
        RefundAttemptRegistry.store(wire("R1", id, 100), cb)
        assertTrue(answer("R1", 100))
        RefundAttemptRegistry.store(wire("R1", id, 200), cb)
        assertFalse(answer("R1", 200))
    }

    @Test
    fun uniqueAttemptIdsDeliverBothPartialRefunds() {
        RefundAttemptRegistry.store(wire("R2", "R2#refund-a", 100), cb)
        assertTrue(answer("R2", 100))
        RefundAttemptRegistry.store(wire("R2", "R2#refund-b", 200), cb)
        assertTrue(answer("R2", 200))
        assertEquals(listOf(100L, 200L), got.map { it.amount })
        assertNull(RefundAttemptRegistry.lookupOpenByOrder("TID001", "R2"))
    }

    @Test
    fun answerGoesToTheLatestOpenRefundOfThatOrderOnly() {
        RefundAttemptRegistry.store(wire("R3", "R3#refund-stale", 100), cb)
        RefundAttemptRegistry.store(wire("R3", "R3#refund-live", 200), cb)
        RefundAttemptRegistry.store(wire("R4", "R4#refund-x", 300), cb)
        assertEquals("R3#refund-live", RefundAttemptRegistry.lookupOpenByOrder("TID001", "R3")?.attemptId)
        assertNull(RefundAttemptRegistry.lookupOpenByOrder("TID002", "R3"))
    }
}
