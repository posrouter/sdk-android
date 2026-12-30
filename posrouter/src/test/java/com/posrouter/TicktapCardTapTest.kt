package com.posrouter

import com.posrouter.core.local.LocalDeepLinkUriBuilder
import com.posrouter.core.local.LocalRouteExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NZPOS-TTCARD-001: TickTap card opt-in + result handling. */
class TicktapCardTapTest {

    private val goodUrl =
        "https://pay.aiic.nz/ztag?uid=04A1B2C3D4E5F6&picc_data=ABCDEF0123456789ABCDEF0123456789&enc=00112233445566778899AABBCCDDEEFF&cmac=0011223344556677"

    @Test
    fun extrasWinOverLegacyQueryParams() {
        val other = goodUrl.replace("cmac=0011223344556677", "cmac=FFEEDDCCBBAA9988")
        val tap = TicktapCardTap.fromCallback(goodUrl, "04A1B2C3D4E5F6", other, "XXXX1111")
        assertNotNull(tap)
        assertEquals(goodUrl, tap!!.nfcUrl)
        assertEquals("E5F6", tap.uidLast4)
    }

    @Test
    fun legacySenderStillAcceptedFromQuery() {
        val tap = TicktapCardTap.fromCallback(null, null, goodUrl, "04A1B2C3D4E5F6")
        assertEquals(goodUrl, tap?.nfcUrl)
        assertNull(TicktapCardTap.fromCallback(null, null, null, null))
        assertNull(TicktapCardTap.fromCallback("https://evil.example/ztag?x=1", null, null, null))
    }

    @Test
    fun extraKeysAreTheDocumentedOnes() {
        assertEquals("nfcUrl", TicktapCardTap.EXTRA_NFC_URL)
        assertEquals("uid", TicktapCardTap.EXTRA_UID)
    }

    @Test
    fun linkCarriesTapDetectsLeaks() {
        assertTrue(TicktapCardTap.linkCarriesTap("ezypos://pay_result?status=TICKTAP_CARD&nfcUrl=x"))
        assertTrue(TicktapCardTap.linkCarriesTap("ezypos://pay_result?status=TICKTAP_CARD&uid=E5F6"))
        assertTrue(TicktapCardTap.linkCarriesTap("ezypos://pay_result?relay=" + java.net.URLEncoder.encode(goodUrl, "UTF-8")))
        assertFalse(TicktapCardTap.linkCarriesTap("ezypos://pay_result?relay=kiosk&type=PAY&status=TICKTAP_CARD&orderid=1"))
        assertFalse(TicktapCardTap.linkCarriesTap(null))
    }

    @Test
    fun acceptsOnlyTruthyFlag() {
        assertTrue(TicktapCardTap.isAccepted(mapOf("acceptTicktapCard" to "1")))
        assertTrue(TicktapCardTap.isAccepted(mapOf("acceptTicktapCard" to "TRUE")))
        assertTrue(TicktapCardTap.isAccepted(mapOf("acceptTicktapCard" to " yes ")))
        assertFalse(TicktapCardTap.isAccepted(mapOf("acceptTicktapCard" to "0")))
        assertFalse(TicktapCardTap.isAccepted(mapOf("acceptTicktapCard" to "on")))
        assertFalse(TicktapCardTap.isAccepted(emptyMap()))
        assertFalse(TicktapCardTap.isAccepted(null))
    }

    @Test
    fun recognisesStatusWord() {
        assertTrue(TicktapCardTap.isTicktapStatus("TICKTAP_CARD"))
        assertTrue(TicktapCardTap.isTicktapStatus(" ticktap_card "))
        assertFalse(TicktapCardTap.isTicktapStatus("SUCCESS"))
        assertFalse(TicktapCardTap.isTicktapStatus(null))
    }

    @Test
    fun wellFormedLinkIsAccepted() {
        assertTrue(TicktapCardTap.isTicktapLink(goodUrl))
        assertTrue(TicktapCardTap.isTicktapLink(goodUrl.replace("https://pay.aiic.nz/", "https://PAY.AIIC.NZ:443/")))
    }

    @Test
    fun rejectsOtherLinks() {
        val bad = listOf(
            goodUrl.replace("https://", "http://"),
            goodUrl.replace("pay.aiic.nz", "pay.aiic.nz.evil.com"),
            goodUrl.replace("pay.aiic.nz", "pay.aiic.nz:8443"),
            goodUrl.replace("https://", "https://user@"),
            "$goodUrl#frag",
            goodUrl.replace("/ztag", "/ztag/x"),
            goodUrl.replace("&cmac=0011223344556677", ""),
            "$goodUrl&uid=AAAA",
            goodUrl.replace("cmac=0011223344556677", "cmac="),
            goodUrl.replace("cmac=0011223344556677", "cmac=00 11"),
            goodUrl.replace("cmac=0011223344556677", "cmac=<script>"),
            goodUrl + "&x=" + "A".repeat(1100),
            ""
        )
        for (u in bad) assertFalse("should reject: ${u.take(80)}", TicktapCardTap.isTicktapLink(u))
    }

    @Test
    fun fromCallbackKeepsLinkAndMasksUid() {
        val tap = TicktapCardTap.fromCallback(goodUrl, "04a1b2c3d4e5f6")
        assertNotNull(tap)
        assertEquals(goodUrl, tap!!.nfcUrl)
        assertEquals("E5F6", tap.uidLast4)
        // uid missing from the callback → read from the link
        assertEquals("E5F6", TicktapCardTap.fromCallback(goodUrl, null)!!.uidLast4)
        assertNull(TicktapCardTap.fromCallback("https://example.com/x", "04A1"))
        assertNull(TicktapCardTap.fromCallback(null, "04A1"))
    }

    @Test
    fun toStringNeverPrintsTheLinkOrFullUid() {
        val tap = TicktapCardTap.fromCallback(goodUrl, "04A1B2C3D4E5F6")!!
        val s = tap.toString()
        assertFalse(s.contains("picc_data"))
        assertFalse(s.contains("cmac"))
        assertFalse(s.contains("04A1B2C3D4E5F6"))
        assertTrue(s.contains("E5F6"))
        // and the data class around it does not either
        val r = result(tap)
        assertFalse(r.toString().contains("picc_data"))
        assertFalse(r.toString().contains("04A1B2C3D4E5F6"))
    }

    @Test
    fun jsonNeverCarriesTheLink() {
        val r = result(TicktapCardTap.fromCallback(goodUrl, "04A1B2C3D4E5F6")!!)
        val json = r.toJsonString()
        assertFalse(json.contains("pay.aiic.nz"))
        assertFalse(json.contains("picc_data"))
        assertFalse(json.contains("04A1B2C3D4E5F6"))
        assertTrue(json.contains("TICKTAP_CARD"))
        val back = PaymentResult.fromJson(json)
        assertNull(back.ticktapCard)
        assertEquals(PaymentStatus.ERROR, back.status)
        assertEquals("E5F6", back.metadata[TicktapCardTap.META_UID_LAST4])
    }

    @Test
    fun maskForLogHidesLinkAndUid() {
        val enc = java.net.URLEncoder.encode(goodUrl, "UTF-8")
        val cb = "posrouter-kiosk://pay_result?type=PAY&status=TICKTAP_CARD&orderid=EZY1&nfcUrl=$enc&uid=04A1B2C3D4E5F6&emvResultCode=-4123"
        val masked = TicktapCardTap.maskForLog(cb)
        assertFalse(masked.contains("picc_data"))
        assertFalse(masked.contains("pay.aiic.nz"))
        assertFalse(masked.contains("04A1B2C3D4E5F6"))
        assertTrue(masked.contains("nfcUrl=<${enc.length} chars>"))
        assertTrue(masked.contains("uid=…E5F6"))
        assertTrue(masked.contains("status=TICKTAP_CARD"))
        assertTrue(masked.contains("emvResultCode=-4123"))
        // other callbacks untouched
        val plain = "ezypos://pay_result?type=PAY&status=SUCCESS&orderid=EZY1"
        assertEquals(plain, TicktapCardTap.maskForLog(plain))
        assertEquals("", TicktapCardTap.maskForLog(null))
    }

    @Test
    fun payDeepLinkCarriesFlagOnlyWhenOptedIn() {
        val on = LocalDeepLinkUriBuilder.buildPayUriString(wire(mapOf("acceptTicktapCard" to "1")), LocalParamSeparator.AMPERSAND, config())
        assertEquals(
            "ezypos://pay?amount=0.50&currency=NZD&orderid=GM001&method=emv_card&acceptTicktapCard=1&callback_url=posrouter-kiosk://pay_result",
            on
        )
        val off = LocalDeepLinkUriBuilder.buildPayUriString(wire(emptyMap()), LocalParamSeparator.AMPERSAND, config())
        assertFalse(off.contains("acceptTicktapCard"))
        val no = LocalDeepLinkUriBuilder.buildPayUriString(wire(mapOf("acceptTicktapCard" to "0")), LocalParamSeparator.AMPERSAND, config())
        assertFalse(no.contains("acceptTicktapCard"))
    }

    @Test
    fun payLensDataCarriesFlagOnlyWhenOptedIn() {
        assertTrue(LocalRouteExecutor.buildPayLensData(wire(mapOf("acceptTicktapCard" to "1")), config()).contains("acceptTicktapCard=1"))
        assertFalse(LocalRouteExecutor.buildPayLensData(wire(emptyMap()), config()).contains("acceptTicktapCard"))
    }

    @Test
    fun flagIsWrittenIntoTheNatsWire() {
        // A remote initiator's flag reaches the terminal inside the pay request metadata (WirePaymentRequest JSON).
        // (Reading it back uses org.json, which is a stub on the plain JVM — covered on device.)
        assertTrue(wire(mapOf("acceptTicktapCard" to "1")).toJsonString().contains("\"metadata\":{\"acceptTicktapCard\":\"1\"}"))
    }

    private fun result(tap: TicktapCardTap) = PaymentResult(
        terminalId = "TID001",
        status = PaymentStatus.ERROR,
        transactionId = null,
        amount = 50,
        currency = "NZD",
        message = "TICKTAP_CARD",
        orderId = "EZY1",
        metadata = mapOf("acquirerStatus" to "TICKTAP_CARD", TicktapCardTap.META_UID_LAST4 to "E5F6"),
        ticktapCard = tap
    )

    private fun wire(metadata: Map<String, String>) = WirePaymentRequest(
        terminalId = "TID001",
        amount = 50,
        currency = "NZD",
        targetPackageName = "ezypay.com.globe.cardpos",
        targetScheme = "ezypos://",
        acquirerCode = "SUPY",
        merchantId = "abc123",
        orderId = "GM001",
        attemptId = "GM001#1",
        attemptCode = "SUPY",
        method = "emv_card",
        metadata = metadata
    )

    private fun config() = POSRouterConfig(
        participantCode = "SUPY",
        participantKey = "key",
        terminalId = "TID001",
        acquirerCode = "SUPY",
        merchantId = "abc123",
        callbackUrl = "posrouter-kiosk://pay_result",
        localParamSeparator = LocalParamSeparator.AMPERSAND
    )
}
