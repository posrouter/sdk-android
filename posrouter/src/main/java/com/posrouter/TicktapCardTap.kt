package com.posrouter

import java.net.URI
import java.util.Locale

/**
 * One tap of a TickTap prepaid card that the acquirer (EzyPay) recognised and handed back **uncharged**
 * (NZPOS-TTCARD-001). The initiator charges it itself (NexPOS → NEXONE → TickTap).
 *
 * [nfcUrl] is the card's SDM-signed link for this tap: a single-use **bearer credential**. It is never
 * put in [PaymentResult.metadata] (metadata is published over NATS, queued in the result outbox, stored
 * for status queries and forwarded to the CRM), never serialised by [PaymentResult.toJsonString], and
 * [toString] does not print it. Do not log it, do not persist it, do not open it.
 */
class TicktapCardTap internal constructor(
    val nfcUrl: String,
    /** Last four hex digits of the card UID, for diagnostics only (the full UID stays in [nfcUrl]). */
    val uidLast4: String?
) {
    override fun toString(): String = "TicktapCardTap(nfcUrl=<${nfcUrl.length} chars>, uid=…${uidLast4 ?: "?"})"

    override fun equals(other: Any?): Boolean = other is TicktapCardTap && other.nfcUrl == nfcUrl

    override fun hashCode(): Int = nfcUrl.hashCode()

    companion object {
        /**
         * [PaymentRequest.metadata] key: the caller understands a [TicktapCardTap] result. Only `1` / `true` /
         * `yes` count. Without it nothing changes for anyone — the SDK does not ask the acquirer to recognise
         * TickTap cards and the acquirer behaves exactly as before.
         */
        const val META_ACCEPT = "acceptTicktapCard"

        /** The acquirer's status word for a recognised TickTap card; also put in metadata as `acquirerStatus`. */
        const val ACQUIRER_STATUS = "TICKTAP_CARD"

        /** metadata `failureReason` when the card was tapped on a terminal reached over the network. */
        const val FAILURE_REMOTE_UNSUPPORTED = "TICKTAP_CARD_REMOTE_UNSUPPORTED"

        /** metadata `failureReason` when the acquirer said TICKTAP_CARD but the link it sent is not a TickTap link. */
        const val FAILURE_LINK_INVALID = "TICKTAP_CARD_LINK_INVALID"

        const val MESSAGE_REMOTE_UNSUPPORTED = "TickTap card can't be used on a remote terminal yet"

        /** Short metadata key carrying [uidLast4] (diagnostics). */
        const val META_UID_LAST4 = "ticktapUidLast4"

        /**
         * Legacy (≤1.7.0) callback query params. Since 1.7.1 the tap is never put on the deep-link URI:
         * Android's system_server logs the full data URI of every activity start (`ActivityTaskManager: START
         * u0 {act=VIEW dat=…}`), so a link in the query string ends up in logcat. Senders put it in Intent
         * extras ([EXTRA_NFC_URL] / [EXTRA_UID]), which the system logs only as "(has extras)". Receivers still
         * accept these params from an old sender (that sender already leaked it; refusing would only lose the tap).
         */
        const val PARAM_NFC_URL = "nfcUrl"
        const val PARAM_UID = "uid"

        /** Intent extra (String) with the signed link, on the pay_result callback intent (1.7.1+). */
        const val EXTRA_NFC_URL = "nfcUrl"

        /** Intent extra (String) with the card UID or its last four, on the pay_result callback intent (1.7.1+). */
        const val EXTRA_UID = "uid"

        /**
         * The tap of a TICKTAP_CARD callback: Intent extras first, the legacy query params of an old sender
         * otherwise. Null when neither carries a well-formed TickTap link.
         */
        @JvmStatic
        fun fromCallback(extraNfcUrl: String?, extraUid: String?, uriNfcUrl: String?, uriUid: String?): TicktapCardTap? {
            if (!extraNfcUrl.isNullOrBlank()) return fromCallback(extraNfcUrl, extraUid)
            return fromCallback(uriNfcUrl, uriUid)
        }

        /** Whether a deep link would carry the tap in its query string (a 1.7.0-style leak). */
        @JvmStatic
        fun linkCarriesTap(link: String?): Boolean {
            if (link.isNullOrEmpty()) return false
            val q = link.indexOf('?')
            if (q < 0) return false
            return link.substring(q + 1).split('&').any { pair ->
                val name = pair.substringBefore('=')
                name.equals(PARAM_NFC_URL, ignoreCase = true) || name.equals(PARAM_UID, ignoreCase = true)
            } || link.contains("picc_data", ignoreCase = true)
        }

        private const val MAX_URL_LENGTH = 1024
        private const val MAX_PARAM_LENGTH = 256
        private val REQUIRED_PARAMS = listOf("uid", "picc_data", "enc", "cmac")
        private val PARAM_VALUE = Regex("^[A-Za-z0-9._%-]+$")

        /** Whether [metadata] carries [META_ACCEPT] with a truthy value. */
        @JvmStatic
        fun isAccepted(metadata: Map<String, String>?): Boolean = isTruthy(metadata?.get(META_ACCEPT))

        @JvmStatic
        fun isTruthy(raw: String?): Boolean = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "1", "true", "yes" -> true
            else -> false
        }

        @JvmStatic
        fun isTicktapStatus(statusRaw: String?): Boolean = statusRaw?.trim().equals(ACQUIRER_STATUS, ignoreCase = true)

        /**
         * The tap carried by a TICKTAP_CARD callback, or null when [nfcUrl] is not a well-formed TickTap link
         * (same rule as the acquirer: `https://pay.aiic.nz/ztag?uid&picc_data&enc&cmac`). [uid] is optional;
         * when absent it is read from the link.
         */
        @JvmStatic
        fun fromCallback(nfcUrl: String?, uid: String?): TicktapCardTap? {
            val url = nfcUrl?.trim() ?: return null
            if (!isTicktapLink(url)) return null
            val uidValue = uid?.trim()?.takeIf { it.isNotEmpty() } ?: queryParams(url)?.get("uid")
            return TicktapCardTap(url, lastFour(uidValue))
        }

        /** Strict shape check of a TickTap SDM link. Pure JVM (no android.net.Uri) so it is unit-testable. */
        @JvmStatic
        fun isTicktapLink(url: String): Boolean {
            if (url.isEmpty() || url.length > MAX_URL_LENGTH) return false
            if (url.any { it.code <= 0x20 || it.code >= 0x7F }) return false
            val uri = try { URI(url) } catch (_: Exception) { return false }
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (!uri.host.orEmpty().equals("pay.aiic.nz", ignoreCase = true)) return false
            if (uri.port != -1 && uri.port != 443) return false
            if (uri.rawUserInfo != null || uri.rawFragment != null) return false
            if (uri.rawPath != "/ztag") return false
            val params = queryParams(url) ?: return false
            return REQUIRED_PARAMS.all { name -> params[name]?.let { PARAM_VALUE.matches(it) && it.length <= MAX_PARAM_LENGTH } == true }
        }

        /** Each required param exactly once; null when any appears twice or the query is missing. */
        private fun queryParams(url: String): Map<String, String>? {
            val query = try { URI(url).rawQuery } catch (_: Exception) { null } ?: return null
            val out = HashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val name = pair.substringBefore('=')
                val value = if (pair.contains('=')) pair.substringAfter('=') else ""
                if (name in REQUIRED_PARAMS) {
                    if (out.containsKey(name)) return null
                    out[name] = value
                }
            }
            return out
        }

        @JvmStatic
        fun lastFour(uid: String?): String? =
            uid?.filter { it.isLetterOrDigit() }?.uppercase(Locale.ROOT)?.takeIf { it.length >= 4 }?.takeLast(4)

        /**
         * A callback link safe to log: `nfcUrl` replaced by its length, `uid` by its last four. Everything else
         * is kept as-is. Use on every log line that would otherwise print a pay_result deep link.
         */
        @JvmStatic
        fun maskForLog(link: String?): String {
            if (link.isNullOrEmpty()) return link.orEmpty()
            val q = link.indexOf('?')
            if (q < 0) return link
            val head = link.substring(0, q + 1)
            val masked = link.substring(q + 1).split('&').joinToString("&") { pair ->
                val name = pair.substringBefore('=')
                val value = pair.substringAfter('=', "")
                when {
                    name.equals(PARAM_NFC_URL, ignoreCase = true) -> "$name=<${value.length} chars>"
                    name.equals(PARAM_UID, ignoreCase = true) -> "$name=…${lastFour(value) ?: "?"}"
                    else -> pair
                }
            }
            return head + masked
        }
    }
}
