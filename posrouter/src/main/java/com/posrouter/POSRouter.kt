package com.posrouter

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.posrouter.core.lensing.LensingProtocolEngine
import com.posrouter.core.lensing.LensingState
import com.posrouter.core.lensing.LocalAcquirerLaunchRegistry
import com.posrouter.core.lensing.PendingConnectRegistry
import com.posrouter.core.lensing.PaymentAttemptIdResolver
import com.posrouter.core.lensing.PaymentAttemptKey
import com.posrouter.core.lensing.PaymentAttemptRegistry
import com.posrouter.core.lensing.PaymentClaimRegistry
import com.posrouter.core.lensing.PaymentResultDispatcher
import com.posrouter.core.lensing.PaymentResultSource
import com.posrouter.core.lensing.PaymentVoidRequest
import com.posrouter.core.lensing.RefundAttemptIdResolver
import com.posrouter.core.lensing.RefundAttemptRegistry
import com.posrouter.core.lensing.TerminalEventDispatcher
import com.posrouter.core.lensing.TerminalResultStore
import com.posrouter.core.lensing.VoidedAttemptRegistry
import com.posrouter.core.local.AcquirerCallbackParser
import com.posrouter.core.local.LocalAcquirerLauncher
import com.posrouter.core.local.LocalKioskSelectionLauncher
import com.posrouter.core.local.LocalLaunchMethod
import com.posrouter.core.local.PendingLocalKioskConnectRegistry
import com.posrouter.core.local.RoutePreferencePolicy
import com.posrouter.core.registry.AcquirerRegistry
import com.posrouter.terminal.LensingTerminalService
import com.posrouter.terminal.PendingRemotePayStore
import com.posrouter.terminal.TerminalModeStore
import java.util.Locale
import com.posrouter.terminal.TerminalOverlayWake
import com.posrouter.terminal.TerminalTaskRegistry
import com.posrouter.terminal.TerminalUiForegroundTracker

object POSRouter {

    /**
     * Set by the terminal app. Called with an order id when an acquirer was handed the order and never reported an
     * outcome the SDK could relay (e.g. an initiator void the acquirer stayed silent on). The host finds out what
     * really happened (acquirer query / gateway) and feeds the answer back through [deliverAcquirerCallback]. The
     * SDK never invents that outcome itself; with no handler set, the order is simply left without one.
     */
    @JvmStatic
    @Volatile
    var unresolvedAcquirerOrderHandler: ((orderId: String) -> Unit)? = null

    /**
     * Set by the terminal app: true when it holds a durable record that an acquirer was handed [orderId]. Consulted
     * on an initiator void when the in-memory launch marker is gone (process death), so the void is not answered
     * with a synthesised CANCEL while the acquirer may be charging (Fable R2-B3).
     */
    @JvmStatic
    @Volatile
    var hostAcquirerHoldsOrder: ((orderId: String) -> Boolean)? = null

    /**
     * Set by the terminal app. Asked on an initiator void for an order whose acquirer is running, BEFORE the SDK sends
     * the `ezypos://void` stop deeplink: return true when the host itself owns stopping this order's acquirer (e.g. a
     * Skyzer purchase — Skyzer has no external cancel, and the ezypos stop deeplink would launch EzyPay over Skyzer's
     * live transaction screen and bury it). The SDK then sends no stop deeplink and still only relays the acquirer's
     * real outcome.
     */
    @JvmStatic
    @Volatile
    var hostStopsAcquirer: ((orderId: String) -> Boolean)? = null

    /**
     * Set by the terminal app (process-wide, before [initialize]). Asked for every refund that arrives over NATS, BEFORE the
     * SDK opens an acquirer or brings the terminal to the front. Two things only the host knows:
     *  - which acquirer took the sale. Skyzer has no refund deeplink, so the host must run it ([HostRefundDecision.HostRuns]:
     *    handed over through [POSRouterTerminalListener.onRemotePaymentReceived] with [RemotePaymentRequest.hostRunsRefund],
     *    answered with [publishRefundResult]);
     *  - whether a customer is paying right now. Waking the terminal closes an acquirer screen running in its task, so a
     *    refund must be refused ([HostRefundDecision.Refuse]) without touching the screen.
     * [method] is what the initiator says the sale was taken with; null from older ones. Called off the main thread.
     */
    @JvmStatic
    @Volatile
    var hostDecidesRefund: ((orderId: String, attemptId: String, method: String?) -> HostRefundDecision)? = null

    /** True if the initiator voided any attempt of [orderId] on this terminal (recent). */
    @JvmStatic
    fun isOrderVoided(orderId: String): Boolean {
        val terminalId = LensingContextHolder.config?.terminalId ?: return false
        return com.posrouter.core.lensing.VoidedAttemptRegistry.isOrderVoided(terminalId, orderId)
    }

    fun initialize(context: Context, config: POSRouterConfig) {
        LensingContextHolder.applicationContext = context.applicationContext
        LensingContextHolder.config = config
        LensingContextHolder.routePreference = RoutePreference.AUTO
        if (config.terminalMode) {
            require(!config.terminalLaunchActivityClass.isNullOrBlank()) {
                "terminalLaunchActivityClass is required when terminalMode is true"
            }
            TerminalModeStore.setEnabled(context.applicationContext, true)
            LensingTerminalService.start(context.applicationContext)
        } else {
            TerminalModeStore.setEnabled(context.applicationContext, false)
            LensingProtocolEngine.start(config)
        }
    }

    /** Sets routing preference for [connect], [pay], and [refund]. Unknown values become [RoutePreference.AUTO]. */
    fun setRoutePreference(routePreference: String) {
        LensingContextHolder.routePreference = RoutePreference.normalize(routePreference)
    }

    fun getRoutePreference(): String = LensingContextHolder.routePreference

    /**
     * Whether a same-device POSRouter Kiosk is available for [RoutePreference.LOCAL_POSROUTER_KIOSK]
     * (package installed or `{localKioskScheme}://charge` resolvable). Never throws.
     */
    fun isLocalKioskAvailable(context: Context): Boolean =
        try {
            LocalKioskSelectionLauncher.isAvailable(context, LensingContextHolder.config)
        } catch (_: Exception) {
            false
        }

    fun connect(
        activity: Activity,
        callback: POSRouterCallback,
        routePreference: String? = null
    ) {
        routePreference?.let { setRoutePreference(it) }
        val config = requireConfig()
        val routing = AcquirerRegistry.resolve(config)
        val preference = LensingContextHolder.routePreference

        // Same-device POSRouter Kiosk: launch connect handshake (relay type=CONNECT).
        // Partner UIs that wait for the reverse deeplink (GoMenu) need this — probe-only never confirms.
        if (RoutePreferencePolicy.isLocalPosrouterKiosk(preference)) {
            if (!isLocalKioskAvailable(activity)) {
                callback.onError(
                    POSRouterError(
                        "LOCAL_KIOSK_UNAVAILABLE",
                        "POSRouter Kiosk not visible to this app " +
                            "(not installed, or Android 11+ missing <queries> for " +
                            "com.posrouter.kiosk / posrouter-kiosk)"
                    )
                )
                return
            }
            val callbackUrl = config.callbackUrl?.trim().orEmpty()
            if (callbackUrl.isEmpty()) {
                callback.onError(
                    POSRouterError(
                        "MISSING_CALLBACK_URL",
                        "local_posrouter_kiosk connect requires POSRouterConfig.callbackUrl " +
                            "(e.g. gomenu://pay_result) so the kiosk can relay type=CONNECT"
                    )
                )
                return
            }
            PendingLocalKioskConnectRegistry.enqueue(callback)
            if (!LocalKioskSelectionLauncher.launchConnect(activity, config, notifyConnect = true)) {
                PendingLocalKioskConnectRegistry.clear()
                callback.onError(
                    POSRouterError(
                        "LOCAL_KIOSK_UNAVAILABLE",
                        "Failed to launch POSRouter Kiosk connect"
                    )
                )
                return
            }
            // Do not onResult here — wait for kiosk relay via deliverAcquirerCallback(type=CONNECT)
            // (same waiting pattern GoMenu uses for local activate).
            return
        }

        if (!RoutePreferencePolicy.skipsLocalAttempt(preference) &&
            RoutePreferencePolicy.shouldTryLocal(preference, routing.code)
        ) {
            val launch = LocalAcquirerLauncher.launchConnect(activity, config, routing)
            if (launch.success) {
                val method = requireNotNull(launch.method) { "Successful local launch must include method" }
                callback.onResult(connectResult(config, method))
                return
            }
        }

        if (!RoutePreferencePolicy.shouldFallbackToRemote(preference)) {
            callback.onError(
                POSRouterError("LOCAL_ACQUIRER_UNAVAILABLE", "Local acquirer is not available on this device")
            )
            return
        }

        when (LensingProtocolEngine.currentState()) {
            LensingState.CONNECTED -> callback.onResult(networkConnectResult(config))
            LensingState.DISCOVERING, LensingState.CONNECTING, LensingState.RECONNECTING ->
                PendingConnectRegistry.enqueue(callback)
            LensingState.FAILED ->
                callback.onError(POSRouterError("CONNECT_FAILED", "Lensing engine connection failed"))
            LensingState.IDLE ->
                callback.onError(POSRouterError("NOT_INITIALIZED", "Call initialize() first"))
        }
    }

    fun pay(
        activity: Activity,
        request: PaymentRequest,
        callback: POSRouterCallback,
        routePreference: String? = null
    ) {
        routePreference?.let { setRoutePreference(it) }
        val config = requireConfig()
        val resolvedAttemptId = PaymentAttemptIdResolver.resolve(request.orderId, request.attemptId)
        val routing = AcquirerRegistry.resolve(config, request.attemptCode)
        val wire = request.toWire(config, routing, resolvedAttemptId)
        val preference = LensingContextHolder.routePreference

        if (PaymentClaimRegistry.isClaimed(wire.terminalId, wire.orderId, wire.attemptId)) {
            callback.onError(
                POSRouterError("ALREADY_CLAIMED", "Payment UI already claimed for order ${wire.orderId}")
            )
            return
        }

        // Same-device POSRouter Kiosk method picker (not local acquirer, not NATS).
        if (RoutePreferencePolicy.isLocalPosrouterKiosk(preference)) {
            try {
                PaymentAttemptRegistry.store(wire.copy(method = PaymentRequest.METHOD_SELECTION), callback)
                if (!LocalKioskSelectionLauncher.launchCharge(activity, config, wire)) {
                    PaymentAttemptRegistry.close(wire.terminalId, wire.orderId, wire.attemptId)
                    callback.onError(
                        POSRouterError(
                            "LOCAL_KIOSK_UNAVAILABLE",
                            "POSRouter Kiosk is not installed or callbackUrl is missing"
                        )
                    )
                }
            } catch (e: Exception) {
                PaymentAttemptRegistry.close(wire.terminalId, wire.orderId, wire.attemptId)
                callback.onError(
                    POSRouterError(
                        "LOCAL_KIOSK_UNAVAILABLE",
                        e.message ?: "Failed to launch POSRouter Kiosk"
                    )
                )
            }
            return
        }

        // Terminal method selection is rendered on a remote terminal (NATS), not a local acquirer deeplink.
        if (PaymentRequest.requiresTerminalMethodSelection(request.method)) {
            if (RoutePreference.normalize(preference) == RoutePreference.LOCAL_ONLY) {
                callback.onError(
                    POSRouterError(
                        "LOCAL_TERMINAL_REQUIRED",
                        "Method selection requires remote_only, local_posrouter_kiosk, or kiosk deeplink"
                    )
                )
                return
            }
            LensingProtocolEngine.dispatchTransaction(wire, callback)
            return
        }

        if (!RoutePreferencePolicy.skipsLocalAttempt(preference) &&
            RoutePreferencePolicy.shouldTryLocal(preference, routing.code)
        ) {
            if (!PaymentClaimRegistry.tryAcquireClaim(wire.terminalId, wire.orderId, wire.attemptId)) {
                callback.onError(
                    POSRouterError("ALREADY_CLAIMED", "Payment UI already claimed for order ${wire.orderId}")
                )
                return
            }

            val launch = LocalAcquirerLauncher.launchPay(activity, config, routing, wire)
            if (launch.success) {
                LensingProtocolEngine.publishClaimed(wire)
                PaymentClaimRegistry.releaseClaim(wire.terminalId, wire.orderId, wire.attemptId)
                PaymentAttemptRegistry.store(wire, callback)
                return
            }

            PaymentClaimRegistry.releaseClaim(wire.terminalId, wire.orderId, wire.attemptId)
        }

        if (!RoutePreferencePolicy.shouldFallbackToRemote(preference)) {
            callback.onError(
                POSRouterError("LOCAL_ACQUIRER_UNAVAILABLE", "Local acquirer is not available on this device")
            )
            return
        }

        LensingProtocolEngine.dispatchTransaction(wire, callback)
    }

    fun refund(
        activity: Activity,
        request: RefundRequest,
        callback: POSRouterCallback,
        routePreference: String? = null
    ) {
        routePreference?.let { setRoutePreference(it) }
        val config = requireConfig()
        val resolvedAttemptId = RefundAttemptIdResolver.resolve(request.orderId, request.attemptId)
        val routing = AcquirerRegistry.resolve(config, request.attemptCode)
        val wire = request.toWire(config, routing, resolvedAttemptId)
        val preference = LensingContextHolder.routePreference

        // Same-device POSRouter Kiosk (the route pos-client uses): the Kiosk owns every acquirer,
        // including Skyzer over Inter-App, so the refund is delegated to it exactly like a charge.
        // Without this branch a local_posrouter_kiosk refund skipped the local attempt AND could not
        // fall back to remote (shouldFallbackToRemote=false) → it errored LOCAL_ACQUIRER_UNAVAILABLE
        // and no refund, Skyzer or ezypos, ever reached the terminal.
        if (RoutePreferencePolicy.isLocalPosrouterKiosk(preference)) {
            try {
                RefundAttemptRegistry.store(wire, callback)
                if (!LocalKioskSelectionLauncher.launchRefund(activity, config, wire)) {
                    RefundAttemptRegistry.close(wire)
                    callback.onError(
                        POSRouterError(
                            "LOCAL_KIOSK_UNAVAILABLE",
                            "POSRouter Kiosk is not installed or callbackUrl is missing"
                        )
                    )
                }
            } catch (e: Exception) {
                RefundAttemptRegistry.close(wire)
                callback.onError(
                    POSRouterError(
                        "LOCAL_KIOSK_UNAVAILABLE",
                        e.message ?: "Failed to launch POSRouter Kiosk refund"
                    )
                )
            }
            return
        }

        if (!RoutePreferencePolicy.skipsLocalAttempt(preference) &&
            RoutePreferencePolicy.shouldTryLocal(preference, routing.code)
        ) {
            val launch = LocalAcquirerLauncher.launchRefund(activity, config, routing, wire)
            if (launch.success) {
                RefundAttemptRegistry.store(wire, callback)
                return
            }
        }

        if (!RoutePreferencePolicy.shouldFallbackToRemote(preference)) {
            callback.onError(
                POSRouterError("LOCAL_ACQUIRER_UNAVAILABLE", "Local acquirer is not available on this device")
            )
            return
        }

        LensingProtocolEngine.dispatchRefund(wire, callback)
    }

    /** Clears routing claim only; does not cancel a pending pay callback. */
    fun releasePaymentClaim(orderId: String, attemptId: String? = null) {
        val config = LensingContextHolder.config ?: return
        if (attemptId != null) {
            PaymentClaimRegistry.releaseClaim(config.terminalId, orderId, attemptId)
            return
        }
        PaymentAttemptRegistry.lookupOpenByOrder(config.terminalId, orderId)?.let { wire ->
            PaymentClaimRegistry.releaseClaim(wire.terminalId, wire.orderId, wire.attemptId)
        }
    }

    /** Cancels a pending [pay] callback locally without notifying the remote terminal. */
    fun cancelPendingPayment(orderId: String, attemptId: String? = null) {
        val config = LensingContextHolder.config ?: return
        if (attemptId != null) {
            PaymentAttemptRegistry.cancel(config.terminalId, orderId, attemptId)
            PaymentClaimRegistry.releaseClaim(config.terminalId, orderId, attemptId)
        } else {
            PaymentAttemptRegistry.cancelLatestOpen(config.terminalId, orderId)
            releasePaymentClaim(orderId)
        }
    }

    /**
     * Void an in-flight payment on the remote terminal (soft void — no forced acquirer exit).
     * Publishes [LensingSubjects.voidSubject] and keeps the local [pay] callback until the
     * terminal acks with a cancelled [PaymentResult] (`cancelReason=initiator_void`).
     */
    fun voidPayment(orderId: String, attemptId: String? = null): Boolean {
        val config = LensingContextHolder.config ?: return false
        val wire = when {
            attemptId != null -> PaymentAttemptRegistry.lookup(
                PaymentAttemptKey(config.terminalId, orderId, attemptId)
            )
            else -> PaymentAttemptRegistry.lookupOpenByOrder(config.terminalId, orderId)
        } ?: return false

        val voidReq = PaymentVoidRequest(
            acquirerCode = wire.acquirerCode,
            merchantId = wire.merchantId,
            subMerchantId = wire.subMerchantId,
            terminalId = wire.terminalId,
            orderId = wire.orderId,
            attemptId = wire.attemptId
        )
        return LensingProtocolEngine.publishVoid(voidReq)
    }

    /**
     * Handle acquirer / kiosk reverse callback URI
     * (e.g. gomenu://pay_result?type=CONNECT&status=SUCCESS or …&type=PAY&…).
     * Delivers to a pending [pay]/[connect] callback on this device and publishes to NATS for remote initiators.
     */
    fun deliverAcquirerCallback(uri: Uri): PaymentResult? = deliverAcquirerCallback(uri, null)

    /**
     * Same as [deliverAcquirerCallback] for the whole callback [intent]: since 1.7.1 a TickTap card link
     * ([TicktapCardTap.EXTRA_NFC_URL]) travels in the intent's extras, never in its data URI. Pass the intent
     * you received (onCreate / onNewIntent) so the tap is not lost.
     */
    fun deliverAcquirerCallback(intent: Intent): PaymentResult? {
        val uri = intent.data ?: return null
        return deliverAcquirerCallback(uri, intent.extras)
    }

    /** [deliverAcquirerCallback] with the callback intent's [extras] (see the [Intent] overload). */
    fun deliverAcquirerCallback(uri: Uri, extras: android.os.Bundle?): PaymentResult? {
        val config = LensingContextHolder.config ?: return null

        val type = uri.getQueryParameter("type")?.uppercase(Locale.US).orEmpty()
        if (type == "CONNECT") {
            return completeLocalKioskConnect(uri, config)
        }

        AcquirerCallbackParser.parseRefundCallback(uri, config)?.let { parsed ->
            val enriched = parsed.copy(
                metadata = parsed.metadata + ("operation" to "refund")
            )
            PaymentResultDispatcher.deliver(enriched, PaymentResultSource.LOCAL_CALLBACK)
            return enriched
        }

        val orderId = uri.getQueryParameter("orderid")
            ?: uri.getQueryParameter("orderId")
            ?: return null
        val session = PaymentAttemptRegistry.lookupOpenByOrder(config.terminalId, orderId)
        val attemptId = session?.attemptId
            ?: uri.getQueryParameter("attemptid")
            ?: uri.getQueryParameter("attemptId")
        // 先解析，才能区分 void 后的「仍授权成功」(钱真动了，必须上报) 与「取消/拒绝」(void 已处理，可忽略)。
        var result = AcquirerCallbackParser.parsePayCallback(uri, config, session, extras) ?: return null
        if (attemptId != null &&
            VoidedAttemptRegistry.isVoided(config.terminalId, orderId, attemptId)
        ) {
            if (result.status == PaymentStatus.APPROVED) {
                // 竞态：void 后收单端仍授权成功（卡在停卡前一瞬已刷过）——绝不能丢弃，如实上报让系统可对账/退款。
                android.util.Log.w(
                    "POSRouter",
                    "Void race: acquirer APPROVED after void order=$orderId attempt=$attemptId — surfacing (money moved, not dropping)"
                )
                result = result.copy(metadata = result.metadata + ("voidRace" to "approved_after_void"))
            } else if (result.status == PaymentStatus.CANCELLED && !result.metadata.containsKey("cancelReason")) {
                // The acquirer's cancel answering our own void request: that is what caused it.
                result = result.copy(metadata = result.metadata + ("cancelReason" to PaymentCancelReason.INITIATOR_VOID))
            }
            // Any other acquirer answer for a voided attempt is the void's real outcome and is relayed (the SDK
            // no longer pre-empts it with a synthesised cancel); the ledger drops it if one was already delivered.
        }

        val hadPayCallback = session != null &&
            PaymentAttemptRegistry.hasInitiatorCallback(
                config.terminalId,
                orderId,
                session.attemptId
            )

        PaymentResultDispatcher.deliver(result, PaymentResultSource.LOCAL_CALLBACK)
        return if (hadPayCallback) {
            result.copy(metadata = result.metadata + (META_PAY_CALLBACK_DELIVERED to "1"))
        } else {
            result
        }
    }

    /** Present on [deliverAcquirerCallback] return value when a pending [pay] callback was invoked. */
    const val META_PAY_CALLBACK_DELIVERED = "payCallbackDelivered"

    /**
     * Parses an acquirer reverse callback without publishing or dispatching terminal events.
     * Scheme-agnostic: any registered terminal app may use its own scheme with host [pay_result].
     */
    fun parseAcquirerCallback(uri: Uri): PaymentResult? = parseAcquirerCallback(uri, null)

    /** [parseAcquirerCallback] for the whole callback [intent] (TickTap card link in its extras, 1.7.1+). */
    fun parseAcquirerCallback(intent: Intent): PaymentResult? {
        val uri = intent.data ?: return null
        return parseAcquirerCallback(uri, intent.extras)
    }

    /** [parseAcquirerCallback] with the callback intent's [extras]. */
    fun parseAcquirerCallback(uri: Uri, extras: android.os.Bundle?): PaymentResult? {
        val config = LensingContextHolder.config ?: return null
        AcquirerCallbackParser.parseRefundCallback(uri, config)?.let { return it }
        val orderId = uri.getQueryParameter("orderid")
            ?: uri.getQueryParameter("orderId")
            ?: return null
        val session = PaymentAttemptRegistry.lookupOpenByOrder(config.terminalId, orderId)
        return AcquirerCallbackParser.parsePayCallback(uri, config, session, extras)
    }

    /**
     * Registers a terminal-side pay attempt awaiting method selection (no acquirer launch).
     * Used when payment is initiated via terminal deeplink (e.g. posrouter-kiosk://charge).
     */
    fun registerTerminalPaySelection(request: PaymentRequest): Boolean {
        val config = requireConfig()
        val resolvedAttemptId = PaymentAttemptIdResolver.resolve(request.orderId, request.attemptId)
        val routing = AcquirerRegistry.resolve(config, request.attemptCode)
        val wire = request.toWire(config, routing, resolvedAttemptId).copy(
            method = PaymentRequest.METHOD_SELECTION
        )
        if (PaymentClaimRegistry.isClaimed(wire.terminalId, wire.orderId, wire.attemptId)) {
            return false
        }
        PaymentAttemptRegistry.store(wire, callback = null)
        return true
    }

    /**
     * Publish a payment result to NATS when no acquirer deeplink callback is available.
     * Dedupes by (terminalId, orderId, attemptId).
     */
    fun publishPaymentResult(result: PaymentResult): Boolean {
        val config = LensingContextHolder.config
        val enriched = when {
            result.terminalId.isNotBlank() -> result
            config != null -> result.copy(terminalId = config.terminalId)
            else -> result
        }
        return PaymentResultDispatcher.deliver(
            enriched,
            PaymentResultSource.MANUAL_PUBLISH,
            publishNats = true,
            dispatchTerminal = true
        )
    }

    /**
     * Answers a refund the host ran itself ([hostDecidesRefund]). [result] must carry the orderId and attemptId the refund
     * arrived with. Sent to the initiator only — unlike [publishPaymentResult] it does not come back through this
     * terminal's own listener, because the host has already handled the outcome.
     *
     * Not de-duplicated: each call answers one acquirer transaction the host ran. Initiators reuse a constant attemptId
     * ("<orderId>#refund"), so the first-outcome ledger would swallow a second partial refund that really paid out.
     */
    fun publishRefundResult(result: PaymentResult) {
        val config = LensingContextHolder.config
        val named = if (result.terminalId.isBlank() && config != null) result.copy(terminalId = config.terminalId) else result
        LensingProtocolEngine.publishPaymentResult(
            named.copy(metadata = named.metadata + (RemotePaymentRequest.META_OPERATION to RemotePaymentRequest.OPERATION_REFUND))
        )
    }

    /**
     * Asks terminals over NATS for the final status of [StatusQueryRequest.orderId]. Terminals that
     * recorded an outcome answer to this caller and re-broadcast it on `.result` for every other
     * participant; terminals that do not know the order stay silent. Answers also settle any pending
     * [pay] / [refund] callback for the same attempt.
     */
    fun queryStatus(request: StatusQueryRequest, callback: StatusQueryCallback) {
        val config = LensingContextHolder.config ?: run {
            callback.onError(POSRouterError("NOT_INITIALIZED", "POSRouter.initialize has not been called"))
            return
        }
        val wire = try {
            request.toWire(config)
        } catch (e: IllegalArgumentException) {
            callback.onError(POSRouterError("INVALID_REQUEST", e.message ?: "Invalid status query"))
            return
        }
        LensingProtocolEngine.dispatchStatusQuery(wire, request.timeoutMs, callback)
    }

    /**
     * Terminal mode: remember a final outcome that never went through the SDK (e.g. a same-device
     * charge relayed straight back to the partner app) so [queryStatus] can still be answered.
     * Results passing through [publishPaymentResult] or [deliverAcquirerCallback] are recorded automatically.
     */
    fun recordTerminalResult(result: PaymentResult) {
        val config = LensingContextHolder.config
        val enriched = if (result.terminalId.isBlank() && config != null) {
            result.copy(terminalId = config.terminalId)
        } else {
            result
        }
        TerminalResultStore.record(enriched)
    }

    fun setTerminalListener(listener: POSRouterTerminalListener?) {
        TerminalEventDispatcher.listener = listener
        listener?.onLensingStateChanged(LensingProtocolEngine.currentState().toLensingConnectionState())
        listener?.let { PendingRemotePayStore.drain(it) }
    }

    /**
     * B-side terminal UI visibility. Call from Activity [android.app.Activity.onStart] / [android.app.Activity.onStop]
     * so remote pays skip alert notifications while the terminal screen is already visible.
     */
    fun setTerminalUiForeground(foreground: Boolean) {
        if (LensingContextHolder.config?.terminalMode != true) return
        TerminalUiForegroundTracker.isForeground = foreground
    }

    /**
     * Report the terminal Activity task id (call from [android.app.Activity.onResume]) so background
     * remote pays can [android.app.ActivityManager.moveTaskToFront] without a cold start.
     */
    fun reportTerminalTaskId(taskId: Int) {
        if (LensingContextHolder.config?.terminalMode != true) return
        TerminalTaskRegistry.taskId = taskId
    }

    /** Whether the app can start the terminal UI from background (requires Display over other apps). */
    fun canLaunchTerminalFromBackground(context: Context): Boolean =
        LensingContextHolder.config?.terminalMode == true &&
            TerminalOverlayWake.isPrivileged(context.applicationContext)

    /** Opens system settings for Display over other apps — required on most devices for background wake. */
    fun openTerminalOverlayPermissionSettings(context: Context) {
        if (LensingContextHolder.config?.terminalMode != true) return
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun currentLensingState(): LensingConnectionState =
        LensingProtocolEngine.currentState().toLensingConnectionState()

    /** Canonical ARGB color for a Lensing status indicator (see [LensingConnectionIndicator]). */
    fun lensingIndicatorColor(state: LensingConnectionState = currentLensingState()): Int =
        LensingConnectionIndicator.colorArgb(state)

    /**
     * Re-runs Gateway discovery and opens a fresh NATS session.
     * Use from Setup / Reconnect when the UI is stuck non-CONNECTED.
     */
    fun reconnectLensing() {
        val config = LensingContextHolder.config ?: return
        LensingProtocolEngine.start(config, force = true)
    }

    /**
     * After returning from background, pass [backgroundMs] from [android.os.SystemClock.elapsedRealtime].
     * Refreshes when the socket is dead while state is CONNECTED, or after long idle while not CONNECTED.
     */
    fun refreshLensingConnection(backgroundMs: Long = 0L) {
        LensingProtocolEngine.refreshConnectionIfNeeded(force = false, backgroundMs = backgroundMs)
    }

    /**
     * Launches the local acquirer for an in-flight terminal pay (e.g. after the user picks a method).
     * Returns false when no open attempt exists for [orderId] or the acquirer could not be opened.
     */
    fun launchPendingLocalPay(context: Context, orderId: String, method: String): Boolean {
        val config = LensingContextHolder.config ?: return false
        val wire = PaymentAttemptRegistry.lookupOpenByOrder(config.terminalId, orderId) ?: return false
        val routing = AcquirerRegistry.resolve(config, wire.attemptCode)
        val launch = LocalAcquirerLauncher.launchPay(
            context,
            config,
            routing,
            wire.copy(method = method)
        )
        if (!launch.success) {
            PaymentAttemptRegistry.close(wire.terminalId, wire.orderId, wire.attemptId)
            com.posrouter.core.lensing.PaymentClaimRegistry.releaseClaim(
                wire.terminalId,
                wire.orderId,
                wire.attemptId
            )
            TerminalEventDispatcher.dispatchRemotePaymentLaunchFailed(
                orderId,
                "Could not launch local acquirer"
            )
        } else {
            // 真启动了 acquirer：标记这笔单，使后续 void 走「等真实最终态」那条（保留防竞态窗口）。
            LocalAcquirerLaunchRegistry.markLaunched(config.terminalId, orderId)
        }
        return launch.success
    }

    /**
     * Terminal app signal: it launched a local acquirer (e.g. Skyzer) for [orderId] on its own, not
     * through [launchPendingLocalPay]. Keeps the void fallback window for that order so a live charge
     * is not cancelled out from under it. No-op if lensing is not configured.
     */
    fun markLocalAcquirerLaunched(orderId: String) {
        val config = LensingContextHolder.config ?: return
        LocalAcquirerLaunchRegistry.markLaunched(config.terminalId, orderId)
    }

    private fun connectResult(config: POSRouterConfig, method: LocalLaunchMethod) = PaymentResult(
        terminalId = config.terminalId,
        status = PaymentStatus.APPROVED,
        transactionId = null,
        amount = 0,
        currency = config.currency,
        message = localLaunchMessage(method, "connect"),
        localRouteMethod = method.toPublicRouteMethod()
    )

    private fun localKioskConnectResult(config: POSRouterConfig) = PaymentResult(
        terminalId = config.terminalId,
        status = PaymentStatus.APPROVED,
        transactionId = null,
        amount = 0,
        currency = config.currency,
        message = "POSRouter Kiosk connect confirmed",
        localRouteMethod = LocalRouteMethod.DEEP_LINK
    )

    private fun completeLocalKioskConnect(uri: Uri, config: POSRouterConfig): PaymentResult? {
        val status = uri.getQueryParameter("status")?.trim()?.uppercase(Locale.US).orEmpty()
        val ok = status == "SUCCESS" || status == "APPROVED" || status == "OK"
        if (ok) {
            val result = localKioskConnectResult(config)
            if (!PendingLocalKioskConnectRegistry.completeSuccess(result)) {
                // No pending POSRouter.connect — host handled CONNECT UI-only (still OK).
                return result
            }
            return result
        }
        val error = POSRouterError(
            "CONNECT_FAILED",
            "POSRouter Kiosk connect failed — status=${status.ifBlank { "empty" }}"
        )
        PendingLocalKioskConnectRegistry.completeError(error)
        return PaymentResult(
            terminalId = config.terminalId,
            status = PaymentStatus.DECLINED,
            transactionId = null,
            amount = 0,
            currency = config.currency,
            message = error.message,
            localRouteMethod = LocalRouteMethod.DEEP_LINK
        )
    }

    private fun networkConnectResult(config: POSRouterConfig) = PaymentResult(
        terminalId = config.terminalId,
        status = PaymentStatus.APPROVED,
        transactionId = null,
        amount = 0,
        currency = config.currency,
        message = "Network track connected",
        localRouteMethod = LocalRouteMethod.NETWORK
    )

    private fun localLaunchMessage(method: LocalLaunchMethod?, action: String): String? = when (method) {
        LocalLaunchMethod.EXPLICIT_PACKAGE -> "Local $action launched via explicit intent"
        LocalLaunchMethod.DEEP_LINK -> "Local $action launched via deep link"
        null -> null
    }

    private fun LocalLaunchMethod.toPublicRouteMethod(): LocalRouteMethod = when (this) {
        LocalLaunchMethod.EXPLICIT_PACKAGE -> LocalRouteMethod.EXPLICIT_INTENT
        LocalLaunchMethod.DEEP_LINK -> LocalRouteMethod.DEEP_LINK
    }

    private fun requireConfig(): POSRouterConfig =
        LensingContextHolder.config
            ?: throw IllegalStateException("Call POSRouter.initialize() before connect() or pay()")
}

internal object LensingContextHolder {
    var applicationContext: Context? = null
    var config: POSRouterConfig? = null
    var routePreference: String = RoutePreference.AUTO
}
