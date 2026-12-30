package com.posrouter.core.local

import android.net.Uri
import com.posrouter.LocalParamSeparator
import com.posrouter.POSRouterConfig
import com.posrouter.TicktapCardTap
import com.posrouter.WirePaymentRequest
import com.posrouter.WireRefundRequest
import com.posrouter.core.registry.AcquirerRegistry

internal object LocalDeepLinkUriBuilder {

    fun buildPayUri(request: WirePaymentRequest, config: POSRouterConfig): Uri =
        Uri.parse(buildPayUriString(request, config.localParamSeparator, config))

    fun buildConnectUri(config: POSRouterConfig): Uri =
        Uri.parse(buildConnectUriString(config))

    fun buildRefundUri(request: WireRefundRequest, config: POSRouterConfig): Uri =
        Uri.parse(buildRefundUriString(request, config.localParamSeparator))

    // Void deep link (ezypos://void?orderid|attemptid|reason) — 停收单端在途收款的硬件。
    // 规范 level-1 §5.3：NATS void 只是跨设备回执，停硬件必须另发本 deeplink 给收单 App。
    fun buildVoidUri(targetScheme: String, orderId: String, attemptId: String?, reason: String, separator: LocalParamSeparator): Uri =
        Uri.parse(buildVoidUriString(targetScheme, orderId, attemptId, reason, separator))

    internal fun buildVoidUriString(
        targetScheme: String,
        orderId: String,
        attemptId: String?,
        reason: String,
        separator: LocalParamSeparator = LocalParamSeparator.PIPE
    ): String {
        val scheme = parseScheme(targetScheme)
        val pairs = mutableListOf(LensLocalEncoder.pair("orderid", orderId, separator))
        if (!attemptId.isNullOrBlank()) pairs.add(LensLocalEncoder.pair("attemptid", attemptId, separator))
        pairs.add(LensLocalEncoder.pair("reason", reason, separator))
        return "$scheme://void?${LensLocalEncoder.joinPairs(pairs, separator)}"
    }

    internal fun buildRefundUriString(
        request: WireRefundRequest,
        separator: LocalParamSeparator = LocalParamSeparator.PIPE
    ): String {
        val scheme = parseScheme(request.targetScheme)
        val pairs = listOf(
            LensLocalEncoder.pair("amount", LocalRouteExecutor.formatAmountDecimal(request.amount), separator),
            LensLocalEncoder.pair("orderid", request.orderId, separator)
        )
        return "$scheme://refund?${LensLocalEncoder.joinPairs(pairs, separator)}"
    }

    internal fun buildPayUriString(
        request: WirePaymentRequest,
        separator: LocalParamSeparator = LocalParamSeparator.PIPE,
        config: POSRouterConfig? = null
    ): String {
        val scheme = parseScheme(request.targetScheme)
        val pairs = mutableListOf(
            LensLocalEncoder.pair("amount", LocalRouteExecutor.formatAmountDecimal(request.amount), separator),
            LensLocalEncoder.pair("currency", request.currency, separator),
            LensLocalEncoder.pair("orderid", request.orderId, separator)
        )
        request.remark?.let { pairs.add(LensLocalEncoder.pair("remark", it, separator)) }
        request.method?.let { pairs.add(LensLocalEncoder.pair("method", it, separator)) }
        // NZPOS-TTCARD-001: only when the caller declared it understands a TickTap card result. Absent = the
        // acquirer behaves exactly as before.
        if (TicktapCardTap.isAccepted(request.metadata)) {
            pairs.add(LensLocalEncoder.pair(TicktapCardTap.META_ACCEPT, "1", separator))
        }
        config?.callbackUrl?.let { pairs.add(LensLocalEncoder.pair("callback_url", it, separator)) }
        return "$scheme://pay?${LensLocalEncoder.joinPairs(pairs, separator)}"
    }

    internal fun buildConnectUriString(config: POSRouterConfig): String {
        val routing = AcquirerRegistry.resolve(config)
        val scheme = parseScheme(routing.schemeUri)
        val separator = config.localParamSeparator
        val pairs = mutableListOf(LensLocalEncoder.pair("merchantid", config.merchantId, separator))
        config.callbackUrl?.let { pairs.add(LensLocalEncoder.pair("callback_url", it, separator)) }
        return "$scheme://connect?${LensLocalEncoder.joinPairs(pairs, separator)}"
    }

    private fun parseScheme(targetScheme: String): String {
        val normalized = if (targetScheme.contains("://")) targetScheme else "$targetScheme://"
        return normalized.substringBefore("://").ifBlank { "ezypos" }
    }
}
