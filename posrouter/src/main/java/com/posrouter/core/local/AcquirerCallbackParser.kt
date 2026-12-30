package com.posrouter.core.local

import android.net.Uri
import android.os.Bundle
import com.posrouter.POSRouterConfig
import com.posrouter.PaymentCancelReason
import com.posrouter.PaymentResult
import com.posrouter.PaymentStatus
import com.posrouter.TicktapCardTap
import com.posrouter.WirePaymentRequest
import com.posrouter.core.lensing.RefundAttemptIdResolver
import com.posrouter.core.lensing.RefundAttemptRegistry
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

internal object AcquirerCallbackParser {

    /** Level 1: host and query are normative; scheme varies by terminal app (e.g. gomenu, posrouter-kiosk). */
    fun isPayResultCallback(uri: Uri): Boolean =
        uri.host.equals(PAY_RESULT_HOST, ignoreCase = true)

    fun parsePayCallback(
        uri: Uri,
        config: POSRouterConfig,
        session: WirePaymentRequest?,
        extras: Bundle? = null
    ): PaymentResult? {
        if (!isPayResultCallback(uri)) return null

        val type = uri.getQueryParameter("type")?.uppercase().orEmpty()
        if (type.isNotEmpty() && !isPayCallbackType(type)) return null

        val orderId = uri.getQueryParameter("orderid")
            ?: uri.getQueryParameter("orderId")
            ?: return null

        val statusRaw = uri.getQueryParameter("status").orEmpty()
        val transactionId = uri.getQueryParameter("transactionid")
            ?: uri.getQueryParameter("transactionId")
            ?: uri.getQueryParameter("trxid")

        val attemptId = uri.getQueryParameter("attemptid")
            ?: uri.getQueryParameter("attemptId")
            ?: session?.attemptId

        val message = uri.getQueryParameter("message") ?: statusRaw.ifBlank { null }
        val cancelReasonRaw = uri.getQueryParameter("cancel_reason")
            ?: uri.getQueryParameter("cancelReason")
        // On SUCCESS the acquirer app returns the full order object as the `order` param. It carries the
        // charged total (inclusive of any surcharge the terminal added) and the surcharge itself — the
        // requested `session.amount` does not, so trust the returned total when present.
        val orderJson = uri.getQueryParameter("order")
        val orderAmounts = parseEzyposOrderAmounts(orderJson)
        // The acquirer's own charged total, when its order object carried one. This is the only
        // figure that reflects what the customer ACTUALLY paid; everything else below is a request.
        val authoritativeTotal = orderAmounts?.totalCents?.takeIf { it > 0 }
        val status = resolvePayStatus(statusRaw, cancelReasonRaw, message)
        // NZPOS-TTCARD-001: the acquirer recognised a TickTap prepaid card and charged nothing. status stays
        // ERROR (mapStatus of an unknown word — old callers that never asked for this see a plain non-approval);
        // the signed link goes on PaymentResult.ticktapCard only, never into metadata (published / stored / CRM).
        val ticktapStatus = TicktapCardTap.isTicktapStatus(statusRaw)
        val ticktapCard = if (ticktapStatus) {
            // 1.7.1+: the link comes in Intent extras (a URI is logged by system_server); legacy senders: query param.
            TicktapCardTap.fromCallback(
                extras?.getString(TicktapCardTap.EXTRA_NFC_URL),
                extras?.getString(TicktapCardTap.EXTRA_UID),
                uri.getQueryParameter(TicktapCardTap.PARAM_NFC_URL),
                uri.getQueryParameter(TicktapCardTap.PARAM_UID)
            )
        } else null
        val metadata = buildMap {
            // The acquirer's own status word, always carried, so a status our enum has no name for (NOT_FOUND,
            // REFUND, CLOSED…) still reaches the initiator verbatim instead of only as ERROR.
            statusRaw.trim().takeIf { it.isNotEmpty() }?.let { put("acquirerStatus", it) }
            cancelReasonRaw?.trim()?.takeIf { it.isNotEmpty() }?.let { put("cancelReason", it) }
            orderAmounts?.surchargeCents?.let { put("surcharge", it.toString()) }
            // The acquirer's own net settlement for this sale (charged total minus its transaction fee,
            // computed from the merchant's rate — NOT the customer surcharge, which can differ). Carried
            // through for the terminal's Settlement tally and CRM reconciliation; absent when the acquirer
            // had not finished computing it yet (it is written just after the sale saves), in which case
            // nothing downstream invents a figure.
            orderAmounts?.settleCents?.let { put("settle", it.toString()) }
            // Kiosk relay (local_posrouter_kiosk) hands the result back over a bare pay_result deeplink
            // with the card details as query params rather than an acquirer order JSON — parse those first
            // so a direct acquirer order JSON, when present, still overrides them.
            putAll(parseCardDetailsFromQuery(uri))
            putAll(parseEzyposCardDetails(orderJson, uri.getQueryParameter(PARAM_CARD_NUMBER)))
            // A QR / wallet sale carries no card_* fields; its payment method is the acquirer `channel`
            // (WeChat / Alipay). Without this the wallet sale reached the CRM with no method at all.
            putAll(parseEzyposWallet(orderJson))
            // The result handed back belongs to an EARLIER attempt of the same order (ezypay: the gateway refused this
            // attempt because another one is paid / in progress, or this order id already had a result). This request
            // charged nothing; siblingOrderId names the attempt whose result it is, so the initiator books / checks that one.
            uri.getQueryParameter("previous_attempt")?.trim()
                ?.takeIf { it.equals("true", ignoreCase = true) }
                ?.let { put("previousAttempt", "true") }
            uri.getQueryParameter("sibling_order_id")?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= MAX_CARD_FIELD_LENGTH }
                ?.let { put("siblingOrderId", it) }
            // A SUCCESS whose acquirer order object carried no charged total is recorded at the only
            // figure left — the amount we REQUESTED (session.amount). For a cross-border wallet / QR
            // sale the customer pays in the pricing currency after FX, so the requested figure can be
            // far from what was actually captured (seen live: a ¥6.66-requested Alipay sale that
            // actually took ¥3635.91 — the `order` param arrived without total_amount, so the request
            // was booked as the capture). Never pass the requested amount off as the captured one in
            // silence: flag the row so the back office reconciles it against the gateway's authoritative
            // record instead of trusting this provisional figure.
            if (status == PaymentStatus.APPROVED && authoritativeTotal == null) put("amountUnverified", "true")
            if (ticktapStatus) {
                ticktapCard?.uidLast4?.let { put(TicktapCardTap.META_UID_LAST4, it) }
                if (ticktapCard == null && !containsKey("failureReason")) put("failureReason", TicktapCardTap.FAILURE_LINK_INVALID)
            }
        }

        return PaymentResult(
            terminalId = session?.terminalId ?: config.terminalId,
            orderId = orderId,
            attemptId = attemptId,
            attemptCode = session?.attemptCode,
            subMerchantId = session?.subMerchantId,
            status = status,
            transactionId = transactionId,
            // amount is the charged TOTAL (base + surcharge) — the figure the downstream order sync
            // subtracts the surcharge back out of to recover the base, and the receipt splits. Use the
            // acquirer's authoritative total when it returned one. Otherwise fall back to the REQUESTED
            // base, but add back any surcharge the acquirer reported on TOP of it (ezypos/WorldPayPOS,
            // whose callback carries a surcharge but no authoritative total): without this the sync
            // would subtract the surcharge from the base and under-report both base and total by one
            // surcharge (seen live on WorldPayPOS: a 4.00 base booked as base 3.92 / total 4.00). The
            // surcharge may arrive in the acquirer order JSON (orderAmounts) or forwarded on a kiosk
            // relay as the `surcharge` query param (already folded into metadata above).
            amount = authoritativeTotal ?: ((session?.amount ?: 0L) + surchargeFromCallback(orderAmounts, metadata)),
            currency = session?.currency ?: config.currency,
            message = message,
            metadata = metadata,
            ticktapCard = ticktapCard
        )
    }

    /**
     * Total (inclusive), surcharge and net settlement, in minor units, pulled from the acquirer's
     * returned order JSON. [settleCents] is the acquirer's own post-fee settlement for the sale
     * (null until it has computed it); it is not derived here — only passed through if present.
     */
    private data class EzyposOrderAmounts(val totalCents: Long?, val surchargeCents: Long?, val settleCents: Long?)

    /**
     * The surcharge the acquirer added on top of the requested base, in minor units — from the order
     * JSON when the acquirer returned one, otherwise from the `surcharge` the kiosk relay forwarded into
     * metadata. Used only to reconstruct the charged total when the acquirer gave no authoritative one;
     * 0 when none was reported (most sales, and any flow where the surcharge is already in the amount).
     */
    private fun surchargeFromCallback(orderAmounts: EzyposOrderAmounts?, metadata: Map<String, String>): Long =
        orderAmounts?.surchargeCents?.takeIf { it > 0 }
            ?: metadata["surcharge"]?.toLongOrNull()?.takeIf { it > 0 }
            ?: 0L

    /**
     * The `order` callback param is the acquirer order object serialised as JSON. `total_amount_minor`
     * is the charged total in cents; `total_amount` / `display_amount` are decimal-dollar strings —
     * the charged total (surcharge included) and the base sale respectively.
     *
     * The acquirer does NOT send a surcharge of its own: there is no `surcharge` field on the wire (nor
     * `total_amount_minor` / `retail_surcharge`) — confirmed against a live callback. The surcharge is
     * the difference `total_amount − display_amount`, and deriving it here is the only place it is
     * expressed. An explicit `surcharge` field is still honoured first, so a future build that starts
     * sending one is used as-is rather than recomputed.
     */
    private fun parseEzyposOrderAmounts(orderJson: String?): EzyposOrderAmounts? {
        if (orderJson.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(orderJson)
            val totalCents = obj.optLong("total_amount_minor", -1L)
                .takeIf { it > 0 }
                ?: decimalToMinor(obj.optString("total_amount"))
            val displayCents = decimalToMinor(obj.optString("display_amount"))
            val surchargeCents = decimalToMinor(obj.optString("surcharge"))
                ?.takeIf { it > 0 && obj.optBoolean("retail_surcharge", true) }
                ?: if (totalCents != null && displayCents != null && totalCents > displayCents)
                    totalCents - displayCents else null
            // The acquirer's net settlement for this sale (charged total − its transaction fee), decimal
            // dollars like total_amount. Computed by the acquirer from the merchant's rate just after the
            // sale saves, so it may be absent/zero on the first callback; only forwarded when present.
            val settleCents = decimalToMinor(obj.optString("settle_amount"))?.takeIf { it > 0 }
            EzyposOrderAmounts(totalCents, surchargeCents, settleCents)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Card details the acquirer reports for an EMV/card sale, so the terminal can print a standard EFTPOS
     * slip instead of a bare amount. Everything here is optional: a QR / wallet sale carries none of it,
     * and the receipt simply omits what is absent — no field is ever synthesised.
     *
     * The PAN is deliberately reduced to its last four digits **here, at the boundary**, and the full value
     * is never copied into [PaymentResult]: metadata is published over Lensing and forwarded to the back
     * office, so a full PAN entering it would spread cardholder data well past this process.
     */
    private fun parseEzyposCardDetails(orderJson: String?, cardNumberParam: String?): Map<String, String> {
        val obj = orderJson?.takeIf { it.isNotBlank() }?.let {
            try {
                JSONObject(it)
            } catch (e: Exception) {
                null
            }
        }
        fun field(name: String): String? =
            obj?.optString(name)?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

        return buildMap {
            // Each value is capped: it crosses a trust boundary from a third-party app straight into
            // metadata that is published and forwarded, and none of these fields is ever long.
            fun expose(key: String, value: String?) {
                value?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_CARD_FIELD_LENGTH }
                    ?.let { put(key, it) }
            }
            expose("cardScheme", field("card_scheme")?.uppercase())
            expose("cardLast4", lastFourDigits(field("card_number") ?: cardNumberParam))
            expose("cardEntryMode", field("card_pan_entry_mode")?.uppercase())
            expose("cardAppLabel", field("card_app_label")?.let { applicationLabel(it) })
            expose("cardAid", field("card_aid")?.uppercase())
            expose("cardPanSeqNo", field("card_pan_seq_no"))
            expose("authCode", field("auth_code"))
            // debit vs credit. The acquirer promotes card_scheme to the top level but keeps card_class
            // inside the nested `ext_params` JSON string, so without reading there the sale reached the
            // back office with a scheme (VISA) but no class and could not be priced. Prefer a top-level
            // field if a future build hoists it; fall back to ext_params.
            expose("cardClass", (field("card_class") ?: extParam(obj, "card_class"))?.uppercase())
        }
    }

    /**
     * The wallet payment method the acquirer reports for a QR sale (WeChat / Alipay). A card sale carries
     * `card_*` fields; a wallet sale instead carries the acquirer `channel` (e.g. "Wechat" /
     * "AlipayOnline") and none of the card fields, so without this it reached the back office with no
     * payment method at all. `walletType` is set to the value the CRM already stores for these channels
     * (WECHAT_RETAIL / ALIPAY_CN_ONLINE) so classification stays consistent; `channel` is passed through
     * as the brand. A card channel matches neither and sets only `channel` (its scheme is card_scheme).
     */
    private fun parseEzyposWallet(orderJson: String?): Map<String, String> {
        val obj = orderJson?.takeIf { it.isNotBlank() }?.let {
            try {
                JSONObject(it)
            } catch (e: Exception) {
                null
            }
        } ?: return emptyMap()
        val channel = obj.optString("channel").trim()
            .takeIf {
                it.isNotEmpty() && !it.equals("null", ignoreCase = true) && it.length <= MAX_CARD_FIELD_LENGTH
            } ?: return emptyMap()
        val lc = channel.lowercase()
        return buildMap {
            put("channel", channel)
            when {
                lc.contains("wechat") || lc.contains("weixin") -> put("walletType", "WECHAT_RETAIL")
                lc.contains("alipay") -> put("walletType", "ALIPAY_CN_ONLINE")
            }
        }
    }

    /**
     * A value out of the acquirer order's nested `ext_params` (itself a JSON string), where the gateway
     * keeps fields it does not promote to the top level — card_class among them. Returns null when
     * ext_params is absent, the sentinel "NULL", not valid JSON, or the key is missing/blank.
     */
    private fun extParam(obj: JSONObject?, key: String): String? {
        val raw = obj?.optString("ext_params")?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) && !it.equals("NULL", ignoreCase = false) }
            ?: return null
        return try {
            JSONObject(raw).optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        } catch (e: Exception) {
            null
        }
    }

    /** The last four PAN digits, ignoring the masking characters the acquirer pads the value with. */
    private fun lastFourDigits(pan: String?): String? {
        val digits = pan?.filter { it in '0'..'9' }.orEmpty()
        return digits.takeIf { it.length >= 4 }?.takeLast(4)
    }

    /**
     * The EMV tag 50 application label as text. The acquirer sends it hex-encoded, so hex-shaped input is
     * decoded — and dropped if it does not decode to something printable, because a value that was meant
     * to be hex but is not readable text is garbage, and garbage must not reach a receipt. Input that was
     * never hex-shaped is already a plain label and is used as-is.
     */
    private fun applicationLabel(raw: String): String? =
        if (isHexShaped(raw)) decodeHexAscii(raw) else raw

    private fun isHexShaped(value: String): Boolean =
        value.length >= 2 && value.length % 2 == 0 &&
            value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** Hex-encoded printable ASCII → text, or null when it does not decode to printable text. */
    private fun decodeHexAscii(value: String): String? {
        val decoded = buildString {
            for (i in value.indices step 2) {
                val code = value.substring(i, i + 2).toInt(16)
                // Printable ASCII only: anything else means this was not a text label after all.
                if (code < 0x20 || code > 0x7E) return null
                append(code.toChar())
            }
        }
        return decoded.trim().takeIf { it.isNotEmpty() }
    }

    private fun decimalToMinor(value: String?): Long? {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return try {
            BigDecimal(trimmed).multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).longValueExact()
        } catch (e: Exception) {
            null
        }
    }

    fun parseRefundCallback(
        uri: Uri,
        config: POSRouterConfig
    ): PaymentResult? {
        if (!isPayResultCallback(uri)) return null

        val type = uri.getQueryParameter("type")?.uppercase().orEmpty()
        if (type != "REFUND") return null

        val orderId = uri.getQueryParameter("orderid")
            ?: uri.getQueryParameter("orderId")
            ?: return null

        val statusRaw = uri.getQueryParameter("status").orEmpty()
        val transactionId = uri.getQueryParameter("transactionid")
            ?: uri.getQueryParameter("transactionId")
            ?: uri.getQueryParameter("trxid")

        val attemptId = uri.getQueryParameter("attemptid")
            ?: uri.getQueryParameter("attemptId")
            ?: RefundAttemptRegistry.lookupOpenByOrder(config.terminalId, orderId)?.attemptId
            ?: RefundAttemptIdResolver.defaultAttemptId(orderId)

        val pending = RefundAttemptRegistry.lookup(config.terminalId, orderId, attemptId)

        // The amount the acquirer ACTUALLY refunded, forwarded by the kiosk relay as the `amount` query
        // param in minor units (KioskDeeplinks.buildPartnerResultUri, only when > 0). It is read first,
        // like the pay branch trusts the acquirer's own total over the request: `pending.amount` is
        // merely what WE asked for, and a refund where the two differ (possible now that partial
        // refunds are open) is exactly the error the initiator's settle-time check exists to catch —
        // echoing the request back here would make that check pass unconditionally. Kept as a fallback
        // chain so an older kiosk that forwards no amount still yields the request figure, and 0 only
        // when neither is known (the initiator treats 0 as "unknown", not as a mismatch).
        val refundedAmount = uri.getQueryParameter("amount")?.trim()?.toLongOrNull()?.takeIf { it > 0 }

        return PaymentResult(
            terminalId = pending?.terminalId ?: config.terminalId,
            orderId = orderId,
            attemptId = attemptId,
            attemptCode = pending?.attemptCode,
            subMerchantId = pending?.subMerchantId,
            status = mapStatus(statusRaw),
            transactionId = transactionId,
            amount = refundedAmount ?: pending?.amount ?: 0L,
            currency = pending?.currency ?: config.currency,
            message = uri.getQueryParameter("message") ?: statusRaw.ifBlank { null },
            metadata = mapOf("operation" to "refund")
        )
    }

    private fun isPayCallbackType(type: String): Boolean = when (type) {
        "PAY", "CANCEL", "CANCELED", "CANCELLED" -> true
        else -> false
    }

    private fun mapStatus(raw: String): PaymentStatus = when (raw.trim().uppercase()) {
        "SUCCESS", "APPROVED", "OK" -> PaymentStatus.APPROVED
        "DECLINED", "FAILED", "FAILURE", "FAIL" -> PaymentStatus.DECLINED
        "CANCELLED", "CANCELED", "CANCEL", "USER_CANCEL", "USERCANCEL" -> PaymentStatus.CANCELLED
        "" -> PaymentStatus.ERROR
        else -> PaymentStatus.ERROR
    }

    private fun resolvePayStatus(
        statusRaw: String,
        cancelReasonRaw: String?,
        message: String?
    ): PaymentStatus {
        val normalizedReason = cancelReasonRaw?.trim()?.lowercase().orEmpty()
        if (normalizedReason == PaymentCancelReason.USER_CANCEL ||
            normalizedReason == PaymentCancelReason.INITIATOR_VOID
        ) {
            return PaymentStatus.CANCELLED
        }
        // The acquirer's status is relayed as it said it: a FAIL whose message happens to contain "cancel" stays a
        // decline (posrouter relays, it does not reinterpret — Arik 2026-11-22).
        return mapStatus(statusRaw)
    }

    internal fun messageIndicatesUserCancel(message: String?): Boolean {
        val normalized = message?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return false
        return CANCEL_MESSAGE_KEYWORDS.any { normalized.contains(it) }
    }

    private val CANCEL_MESSAGE_KEYWORDS = listOf(
        "cancel",
        "cancelled",
        "canceled",
        "user abort",
        "aborted",
        "trans cancel",
        "transaction cancel",
        "user cancel",
        "payment cancel",
        "操作取消",
        "用户取消",
        "交易取消"
    )

    /**
     * Card/payment-method metadata keys the kiosk relay forwards as query params (see
     * KioskDeeplinks.buildPartnerPayResultUri) and that [parseCardDetailsFromQuery] reads back. Kept in
     * step with the keys [parseEzyposCardDetails] produces so both callback shapes yield the same metadata.
     */
    private val FORWARDED_CARD_KEYS = listOf(
        "cardScheme", "cardLast4", "cardEntryMode", "cardAppLabel",
        "cardAid", "cardPanSeqNo", "authCode", "surcharge", "provider", "cardClass",
        // Tip the cardholder added on the terminal, in minor units (Skyzer `tipAmount`, mapped by the
        // kiosk's SkyzerResultMapper). Only the Skyzer path sets it today: ezypos has no tip field and
        // its `total − display` difference is already booked as `surcharge` above, which is left as-is.
        // Forwarded so the initiator sees the tip on the LIVE result, not only on the replayed deeplink.
        "tip",
        // Wallet (QR) payment method, so the kiosk-relay shape carries it like the order-JSON shape.
        "channel", "walletType",
        // EMV kernel result forwarded by the acquirer on failure/cancel (no order JSON to carry it),
        // so a recognition failure still leaves its reason in metadata → CRM.
        "emvResultCode", "emvResultDesc",
        // Stable code for why a pay did not go through (NOT_SIGNED_IN, APP_LAUNCH_FAILED, NETWORK_ERROR…). The initiator
        // decides on this, never on the wording of `message`.
        "failureReason",
        // Earlier-attempt result relayed by the kiosk (see the ezypos order-JSON shape above).
        "previousAttempt", "siblingOrderId",
        // The Skyzer customer receipt (see KioskDeeplinks.FORWARDED_RESULT_METADATA_KEYS): lets the
        // initiator read the rail off the slip and print it. A whole receipt, not a card field, so it
        // is capped under FORWARDED_LONG_KEYS below rather than the 64-char card cap.
        "skyzerCustomerCopy"
    )

    // Keys that legitimately carry more than a card field's worth of text (a printed receipt). Capped
    // at MAX_SLIP_FIELD_LENGTH instead of MAX_CARD_FIELD_LENGTH, matching the CRM ingest cap (512).
    private val FORWARDED_LONG_KEYS = setOf("skyzerCustomerCopy", "skyzerMerchantCopy")

    /**
     * Card details forwarded as query params by the kiosk relay, which has no acquirer order JSON to
     * carry them. Each value is capped like the order-JSON path: it crosses a trust boundary into
     * metadata that is published and forwarded, and every real value here is short.
     */
    private fun parseCardDetailsFromQuery(uri: Uri): Map<String, String> = buildMap {
        for (key in FORWARDED_CARD_KEYS) {
            val cap = if (key in FORWARDED_LONG_KEYS) MAX_SLIP_FIELD_LENGTH else MAX_CARD_FIELD_LENGTH
            uri.getQueryParameter(key)?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= cap }
                ?.let { put(key, it) }
        }
    }

    private const val PAY_RESULT_HOST = "pay_result"

    /** Acquirer callback param carrying the PAN; only its last four digits are ever kept. */
    private const val PARAM_CARD_NUMBER = "card_number"

    /**
     * Longest card field accepted from the acquirer. These values cross a trust boundary from a
     * third-party app into metadata that is published and forwarded, and the real ones are short — the
     * longest, a 16-byte AID, is 32 hex characters.
     */
    private const val MAX_CARD_FIELD_LENGTH = 64

    /**
     * Longest receipt-sized field accepted from the relay (skyzerCustomerCopy). A Skyzer slip is
     * ~350 chars; 512 matches the CRM ingest metadata cap so both sides truncate identically, and the
     * TRAN line the rail is read from sits near the top, surviving either way.
     */
    private const val MAX_SLIP_FIELD_LENGTH = 512
}
