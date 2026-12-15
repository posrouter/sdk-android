package com.posrouter

/** What the terminal app wants done with a refund that arrived over NATS. See [POSRouter.hostDecidesRefund]. */
sealed class HostRefundDecision {
    /** Open the configured acquirer's refund, as the SDK always did. */
    object SdkRuns : HostRefundDecision()

    /** Only the host can refund this sale: wake it and hand the refund over. */
    object HostRuns : HostRefundDecision()

    /** Answer the initiator with an error and leave the screen alone. */
    data class Refuse(val message: String) : HostRefundDecision()

    /** A redelivery of a refund already running: no answer, no screen. */
    object Ignore : HostRefundDecision()
}
