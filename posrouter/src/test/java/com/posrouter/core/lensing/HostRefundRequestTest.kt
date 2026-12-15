package com.posrouter.core.lensing

import com.posrouter.WireRefundRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostRefundRequestTest {
    private fun wire(method: String?) = WireRefundRequest(
        terminalId = "T1", orderId = "EZY1S", amount = 2280, currency = "NZD", targetPackageName = "p", targetScheme = "ezypos://",
        acquirerCode = "SUPY", merchantId = "M", attemptId = "EZY1S#refund-1", attemptCode = "x", method = method
    )

    @Test
    fun handsTheHostEverythingItNeedsAndNeverLooksLikeAPurchase() {
        val r = LensingProtocolEngine.hostRefundRequest(WireRefundRequest.fromJson(wire("skyzer").toJsonString())!!)
        assertTrue(r.isRefund && r.hostRunsRefund)
        assertNull(r.method)
        assertEquals("skyzer", r.refundMethod)
        assertEquals("EZY1S#refund-1", r.attemptId)
        assertEquals(2280L, r.amountCents)
        assertTrue(r.receivedAtMs!! > 0)
    }

    @Test
    fun olderPosSendsNoMethod() = assertNull(LensingProtocolEngine.hostRefundRequest(wire(null)).refundMethod)
}
