package com.posrouter.core.lensing

import android.util.Log
import com.posrouter.LensingContextHolder
import com.posrouter.PaymentRequest
import com.posrouter.POSRouterConfig
import com.posrouter.StatusQueryCallback
import com.posrouter.StatusQueryResult
import com.posrouter.WirePaymentRequest
import com.posrouter.WireRefundRequest
import com.posrouter.WireStatusQuery
import com.posrouter.core.local.LocalAcquirerLauncher
import com.posrouter.core.local.LocalReachabilityCache
import com.posrouter.core.registry.AcquirerRegistry
import io.nats.client.Connection
import io.nats.client.Dispatcher
import io.nats.client.Message
import io.nats.client.Nats
import io.nats.client.Options
import com.posrouter.POSRouterCallback
import com.posrouter.POSRouterError
import com.posrouter.PaymentResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.min

internal object LensingProtocolEngine {
    private const val TAG = "POSRouter.Lensing"
    /** Terminal-side acquirer handled outside LocalAcquirerLauncher (e.g. Skyzer Inter-App). */
    private const val METHOD_SKYZER = "skyzer"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var natsConnection: Connection? = null
    private var dispatcher: Dispatcher? = null
    private var state: LensingState = LensingState.IDLE
    private var subscriptionScope: LensingSubjectScope? = null
    private var activeConfig: POSRouterConfig? = null
    private var startGeneration = 0

    private val fallbackQueue = ConcurrentLinkedQueue<QueuedMessage>()
    private val resultOutbox = ResultOutbox()
    /** How long to wait for the server to confirm a published result before treating it as not sent. */
    private const val RESULT_CONFIRM_MS = 3_000L
    private const val RESULT_RETRY_MS = 3_000L
    private var reconnectAttempt = 0
    private const val MAX_BACKOFF_MS = 30_000L
    private const val MIN_BACKGROUND_FOR_RECONNECT_MS = 30_000L
    // void 后等收单端真实最终态的时长；到点仍无结果才合成 CANCELLED 兜底（去重保证真实结果先到就胜出）。
    private const val VOID_ACK_FALLBACK_MS = 8_000L
    private val ACTIVE_LENSING_STATES = setOf(
        LensingState.DISCOVERING,
        LensingState.CONNECTING,
        LensingState.CONNECTED,
        LensingState.RECONNECTING
    )
    /** Suppress marking claims from our own NATS publish (subscriber echo). */
    private val ownClaimedEchoKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val subscribedResultScopes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun start(config: POSRouterConfig, force: Boolean = false) {
        if (!force && activeConfig == config && state in ACTIVE_LENSING_STATES) {
            Log.i(TAG, "start skipped — lensing already active (state=$state)")
            return
        }
        activeConfig = config
        val generation = ++startGeneration
        shutdownConnection()
        subscriptionScope = LensingSubjectScope.fromConfig(config)
        setState(LensingState.DISCOVERING)

        scope.launch {
            try {
                if (generation != startGeneration) return@launch
                val credentials = LensingGatewayClient.fetchNatsCredentials(
                    config.participantCode,
                    config.participantKey,
                    GatewayEndpoints.initUrl(config)
                )
                if (generation != startGeneration) return@launch
                AcquirerRegistry.prefetch(config)
                connectNats(
                    credentials.natsUrl,
                    credentials.natsToken,
                    config.participantCode,
                    LensingSubjectScope.fromConfig(config),
                    generation
                )
            } catch (e: Exception) {
                if (generation != startGeneration) return@launch
                if (rejectClockSkew(e)) return@launch
                Log.e(TAG, "Gateway discovery failed, scheduling retry", e)
                setState(LensingState.RECONNECTING)
                scheduleGatewayRetry(config, generation)
            }
        }
    }

    private fun scheduleGatewayRetry(config: POSRouterConfig, generation: Int) {
        scope.launch {
            val delayMs = min(MAX_BACKOFF_MS, 1000L * (1 shl reconnectAttempt.coerceAtMost(5)))
            reconnectAttempt++
            kotlinx.coroutines.delay(delayMs)
            if (generation != startGeneration) return@launch
            try {
                setState(LensingState.DISCOVERING)
                val credentials = LensingGatewayClient.fetchNatsCredentials(
                    config.participantCode,
                    config.participantKey,
                    GatewayEndpoints.initUrl(config)
                )
                if (generation != startGeneration) return@launch
                AcquirerRegistry.prefetch(config)
                reconnectAttempt = 0
                connectNats(
                    credentials.natsUrl,
                    credentials.natsToken,
                    config.participantCode,
                    LensingSubjectScope.fromConfig(config),
                    generation
                )
            } catch (e: Exception) {
                if (generation != startGeneration) return@launch
                if (rejectClockSkew(e)) return@launch
                Log.e(TAG, "Gateway discovery retry failed", e)
                setState(LensingState.RECONNECTING)
                scheduleGatewayRetry(config, generation)
            }
        }
    }

    fun refreshConnectionIfNeeded(force: Boolean = false, backgroundMs: Long = 0L) {
        val config = activeConfig ?: LensingContextHolder.config ?: return
        if (!force && !shouldRefreshConnection(backgroundMs)) return
        Log.i(
            TAG,
            "refreshConnection — force=$force backgroundMs=$backgroundMs state=$state conn=${natsConnection?.status}"
        )
        start(config, force = true)
    }

    private fun shouldRefreshConnection(backgroundMs: Long): Boolean {
        if (connectedButSocketDead()) return true
        if (state == LensingState.FAILED) return true
        if (backgroundMs >= MIN_BACKGROUND_FOR_RECONNECT_MS && state != LensingState.CONNECTED) {
            return true
        }
        return false
    }

    private fun connectedButSocketDead(): Boolean {
        if (state != LensingState.CONNECTED) return false
        val conn = natsConnection ?: return true
        return try {
            conn.status != Connection.Status.CONNECTED
        } catch (_: Exception) {
            true
        }
    }

    private fun rejectClockSkew(e: Exception): Boolean {
        if (e !is LensingException || e.code != CLOCK_SKEW) return false
        Log.e(TAG, "Gateway rejected device clock", e)
        setState(
            LensingState.FAILED,
            POSRouterError(
                CLOCK_SKEW,
                e.message ?: "Device clock is outside the allowed window"
            )
        )
        return true
    }

    private fun setState(newState: LensingState, failure: POSRouterError? = null) {
        val changed = state != newState
        if (!changed && failure == null) return
        if (changed) {
            state = newState
            TerminalEventDispatcher.dispatchLensingState(newState, failure)
            if (LensingContextHolder.config?.terminalMode == true) {
                com.posrouter.terminal.TerminalNotificationRefresher.refresh()
            }
        } else if (failure != null) {
            TerminalEventDispatcher.dispatchFault(failure)
        }
    }

    private fun shutdownConnection() {
        try {
            natsConnection?.close()
        } catch (_: Exception) {
        }
        natsConnection = null
        dispatcher = null
        subscribedResultScopes.clear()
    }

    private fun connectNats(
        url: String,
        token: String,
        participantCode: String,
        subjectScope: LensingSubjectScope,
        generation: Int
    ) {
        if (generation != startGeneration) return
        shutdownConnection()
        subscriptionScope = subjectScope
        setState(LensingState.CONNECTING)
        try {
            val options = Options.builder()
                .server(url)
                .userInfo(participantCode, token)
                .connectionListener { _, type ->
                    when (type) {
                        io.nats.client.ConnectionListener.Events.DISCONNECTED ->
                            setState(LensingState.RECONNECTING)
                        io.nats.client.ConnectionListener.Events.RECONNECTED -> {
                            setState(LensingState.CONNECTED)
                            reconnectAttempt = 0
                            flushFallbackQueue()
                            flushResultOutbox()
                        }
                        io.nats.client.ConnectionListener.Events.CONNECTED ->
                            setState(LensingState.CONNECTED)
                        else -> Unit
                    }
                }
                .build()

            if (generation != startGeneration) return
            natsConnection = Nats.connect(options)
            if (generation != startGeneration) {
                shutdownConnection()
                return
            }
            dispatcher = natsConnection?.createDispatcher { }
            setState(LensingState.CONNECTED)
            reconnectAttempt = 0
            setupTerminalSubscriptions(subjectScope)
            flushFallbackQueue()
            flushResultOutbox()
        } catch (e: Exception) {
            if (generation != startGeneration) return
            Log.w(TAG, "NATS connect failed, scheduling retry", e)
            setState(LensingState.RECONNECTING)
            scheduleReconnect(url, token, participantCode, subjectScope, generation)
        }
    }

    private fun scheduleReconnect(
        url: String,
        token: String,
        participantCode: String,
        subjectScope: LensingSubjectScope,
        generation: Int
    ) {
        scope.launch {
            val delayMs = min(MAX_BACKOFF_MS, 1000L * (1 shl reconnectAttempt))
            reconnectAttempt++
            kotlinx.coroutines.delay(delayMs)
            if (generation != startGeneration) return@launch
            connectNats(url, token, participantCode, subjectScope, generation)
        }
    }

    fun currentState(): LensingState = state

    fun publishClaimed(wire: WirePaymentRequest) {
        val claim = PaymentClaim(wire.terminalId, wire.orderId, wire.attemptId)
        PaymentClaimRegistry.markClaimed(claim)
        val echoKey = PaymentAttemptKey(wire.terminalId, wire.orderId, wire.attemptId).storageKey()
        ownClaimedEchoKeys.add(echoKey)
        publishToSubject(
            LensingSubjects.claimedSubject(LensingSubjectScope.fromWire(wire)),
            claim.toJsonString()
        )
    }

    fun dispatchTransaction(request: WirePaymentRequest, callback: POSRouterCallback) {
        val targetSubject = LensingSubjects.paySubject(LensingSubjectScope.fromWire(request))
        val payloadBytes = request.toJsonString().toByteArray(Charsets.UTF_8)

        val connection = natsConnection
        if (connection == null || state != LensingState.CONNECTED) {
            // Fail now instead of queueing (1.6.17): a pay replayed after the initiator already gave up
            // would reach the terminal with nobody waiting — a charge with no order. A void cannot be
            // queued behind it (publishVoid needs a live connection), so the pay must not be queued either.
            callback.onError(
                POSRouterError(
                    if (state == LensingState.IDLE || state == LensingState.FAILED) "NOT_INITIALIZED" else "NOT_CONNECTED",
                    "POSRouter network not connected"
                )
            )
            return
        }

        PaymentAttemptRegistry.store(request, callback)

        ensureSubscriptionsForWire(request)

        try {
            connection.publish(targetSubject, payloadBytes)
            Log.i(TAG, "Pay dispatched on NATS for order ${request.orderId} attempt ${request.attemptId}")
        } catch (e: Exception) {
            // Reported as failed → must not be re-sent later behind the caller's back (see above).
            PaymentAttemptRegistry.close(request.terminalId, request.orderId, request.attemptId)
            callback.onError(POSRouterError("PUBLISH_FAILED", e.message ?: "Failed to publish"))
        }
    }

    fun dispatchRefund(request: WireRefundRequest, callback: POSRouterCallback) {
        val targetSubject = LensingSubjects.refundSubject(request.subjectScope())
        val payloadBytes = request.toJsonString().toByteArray(Charsets.UTF_8)

        val connection = natsConnection
        if (connection == null || state != LensingState.CONNECTED) {
            if (state == LensingState.IDLE || state == LensingState.FAILED) {
                callback.onError(POSRouterError("NOT_INITIALIZED", "Lensing engine not connected"))
            } else {
                RefundAttemptRegistry.store(request, callback)
                callback.onError(POSRouterError("CONNECTING", "Refund queued until NATS reconnects"))
            }
            return
        }

        RefundAttemptRegistry.store(request, callback)

        try {
            connection.publish(targetSubject, payloadBytes)
            Log.i(TAG, "Refund dispatched on NATS for order ${request.orderId} attempt ${request.attemptId}")
        } catch (e: Exception) {
            RefundAttemptRegistry.close(request)
            callback.onError(POSRouterError("PUBLISH_FAILED", e.message ?: "Failed to publish refund"))
        }
    }

    fun publishPaymentResult(result: PaymentResult) {
        val subjectScope = resolveResultScope(result) ?: return
        resultOutbox.add(LensingSubjects.resultSubject(subjectScope), result.toJsonString())
        Log.i(TAG, "Payment result queued for order ${result.orderId} attempt=${result.attemptId} status=${result.status} state=$state")
        flushResultOutbox()
    }

    /** Sends queued results off the caller's thread; whatever could not be confirmed is retried. */
    private fun flushResultOutbox() {
        scope.launch {
            val sent = resultOutbox.flush(::sendResultConfirmed)
            if (sent > 0) Log.i(TAG, "Payment results sent: $sent")
            val left = resultOutbox.size()
            if (left == 0) return@launch
            Log.w(TAG, "Payment results still waiting: $left (state=$state)")
            // Not connected → the (re)connect handlers flush. Connected but unconfirmed → try again shortly.
            if (natsConnection?.status == Connection.Status.CONNECTED &&
                resultRetryScheduled.compareAndSet(false, true)
            ) {
                delay(RESULT_RETRY_MS)
                resultRetryScheduled.set(false)
                flushResultOutbox()
            }
        }
    }

    private val resultRetryScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun sendResultConfirmed(subject: String, payload: String): Boolean {
        val connection = natsConnection ?: return false
        return try {
            if (connection.status != Connection.Status.CONNECTED) return false
            connection.publish(subject, payload.toByteArray(Charsets.UTF_8))
            // publish() only buffers; the round trip is what shows the socket was alive.
            connection.flush(java.time.Duration.ofMillis(RESULT_CONFIRM_MS))
            true
        } catch (e: Exception) {
            Log.w(TAG, "Result not confirmed on $subject — kept for resend", e)
            false
        }
    }

    private fun resolveResultScope(result: PaymentResult): LensingSubjectScope? {
        val config = LensingContextHolder.config
        val tid = result.terminalId.ifBlank { config?.terminalId.orEmpty() }
        if (tid.isBlank()) return null
        val orderId = result.orderId
        val attemptId = result.attemptId
        if (orderId != null && attemptId != null) {
            PaymentAttemptRegistry.lookup(PaymentAttemptKey(tid, orderId, attemptId))?.let {
                return LensingSubjectScope.fromWire(it)
            }
            RefundAttemptRegistry.lookup(tid, orderId, attemptId)?.let {
                return it.subjectScope()
            }
        }
        val cfg = config ?: return null
        return LensingSubjectScope(
            acquirerCode = cfg.acquirerCode,
            merchantId = cfg.merchantId,
            subMerchantId = result.subMerchantId ?: cfg.subMerchantId,
            terminalId = tid
        )
    }

    fun publishVoid(request: PaymentVoidRequest): Boolean {
        val connection = natsConnection
        if (connection == null || state != LensingState.CONNECTED) {
            Log.w(TAG, "Cannot publish void: NATS not connected")
            return false
        }
        VoidedAttemptRegistry.mark(request.terminalId, request.orderId, request.attemptId)
        return try {
            publishToSubject(LensingSubjects.voidSubject(request.subjectScope()), request.toJsonString())
            Log.i(
                TAG,
                "Void published for order ${request.orderId} attempt ${request.attemptId}"
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to publish void for order ${request.orderId}", e)
            false
        }
    }

    internal fun acknowledgeInitiatorVoid(voidReq: PaymentVoidRequest, session: WirePaymentRequest?) {
        val config = LensingContextHolder.config
        val result = PaymentResult(
            terminalId = voidReq.terminalId,
            orderId = voidReq.orderId,
            attemptId = voidReq.attemptId,
            attemptCode = session?.attemptCode,
            status = com.posrouter.PaymentStatus.CANCELLED,
            transactionId = null,
            amount = session?.amount ?: 0L,
            currency = session?.currency ?: config?.currency.orEmpty(),
            message = "Voided by initiator",
            metadata = mapOf("cancelReason" to com.posrouter.PaymentCancelReason.INITIATOR_VOID)
        )
        PaymentResultDispatcher.deliver(
            result,
            PaymentResultSource.VOID_ACK,
            dispatchTerminal = false
        )
        TerminalEventDispatcher.dispatchRemotePaymentVoided(
            voidReq.orderId,
            voidReq.attemptId,
            result.message
        )
        Log.i(TAG, "Void ack published for order ${voidReq.orderId} attempt ${voidReq.attemptId}")
    }

    /**
     * A claim from another device on this terminal lane. When this device also initiated the pay (same
     * MID/TID as its terminal), [ensureSubscriptionsForWire] skips the initiator's claimed subscription
     * because the scope is already subscribed by the terminal role, so the claim must reach the
     * initiator's callback from here.
     */
    internal fun handleRemoteClaim(claim: PaymentClaim) {
        PaymentClaimRegistry.markClaimed(claim)
        PaymentAttemptRegistry.callbackFor(claim.terminalId, claim.orderId, claim.attemptId)
            ?.onClaimed(claim.orderId, claim.attemptId)
    }

    private fun setupTerminalSubscriptions(subjectScope: LensingSubjectScope) {
        val connection = natsConnection ?: return
        val subDispatcher = dispatcher ?: connection.createDispatcher { }.also { dispatcher = it }

        subDispatcher.subscribe(LensingSubjects.claimedSubject(subjectScope)) { msg ->
            PaymentClaim.fromJson(String(msg.data, Charsets.UTF_8))?.let { claim ->
                val echoKey = PaymentAttemptKey(claim.terminalId, claim.orderId, claim.attemptId)
                    .storageKey()
                if (ownClaimedEchoKeys.remove(echoKey)) {
                    Log.d(TAG, "Ignored own claimed echo for order ${claim.orderId}")
                    return@let
                }
                handleRemoteClaim(claim)
                Log.i(TAG, "Payment UI claimed by remote for order ${claim.orderId} attempt ${claim.attemptId}")
            }
        }

        subDispatcher.subscribe(LensingSubjects.paySubject(subjectScope)) { msg ->
            handleIncomingPay(String(msg.data, Charsets.UTF_8))
        }

        subDispatcher.subscribe(LensingSubjects.resultSubject(subjectScope)) { msg ->
            handleIncomingResult(String(msg.data, Charsets.UTF_8))
        }

        subDispatcher.subscribe(LensingSubjects.voidSubject(subjectScope)) { msg ->
            handleIncomingVoid(String(msg.data, Charsets.UTF_8))
        }

        subDispatcher.subscribe(LensingSubjects.refundSubject(subjectScope)) { msg ->
            handleIncomingRefund(String(msg.data, Charsets.UTF_8))
        }

        if (LensingContextHolder.config?.terminalMode == true) {
            subDispatcher.subscribe(LensingSubjects.querySubject(subjectScope)) { msg ->
                handleIncomingQuery(msg)
            }
            subDispatcher.subscribe(LensingSubjects.merchantQueryWildcard(subjectScope)) { msg ->
                handleIncomingQuery(msg)
            }
        }

        subscribedResultScopes.add(resultScopeKey(subjectScope))
    }

    /**
     * Answers only when this terminal recorded a final outcome; unknown orders stay silent so the
     * querier can tell "nobody knows" from a real answer. Each answer goes to the querier's inbox
     * and is re-broadcast on `.result` so every participant can reconcile.
     */
    private fun handleIncomingQuery(msg: Message) {
        val query = WireStatusQuery.fromJson(String(msg.data, Charsets.UTF_8)) ?: run {
            Log.w(TAG, "Ignoring unparseable status query")
            return
        }
        val config = LensingContextHolder.config ?: return
        if (query.isBroadcast && query.subMerchantId != null && query.subMerchantId != config.subMerchantId) {
            return
        }
        val records = TerminalResultStore.find(query.orderId, query.attemptId, query.operation)
        if (records.isEmpty()) {
            Log.d(TAG, "Status query ${query.queryId} order=${query.orderId}: unknown here, not answering")
            return
        }
        val replyTo = msg.replyTo?.takeIf { it.isNotBlank() }
        records.forEach { record ->
            val answer = record.copy(metadata = record.metadata + (StatusQueryResult.META_QUERY_ID to query.queryId))
            val payload = answer.toJsonString()
            replyTo?.let { publishToSubject(it, payload) }
            resolveResultScope(answer)?.let { publishToSubject(LensingSubjects.resultSubject(it), payload) }
        }
        Log.i(
            TAG,
            "Status query ${query.queryId} from ${query.requestedBy} order=${query.orderId}: answered ${records.size}"
        )
    }

    /**
     * Publishes [query] with a private inbox as reply subject and collects terminal answers until
     * [timeoutMs] elapses. Answers also settle any pending pay/refund callback for the same attempt.
     */
    fun dispatchStatusQuery(query: WireStatusQuery, timeoutMs: Long, callback: StatusQueryCallback) {
        val connection = natsConnection
        if (connection == null || state != LensingState.CONNECTED) {
            mainScope.launch {
                callback.onError(POSRouterError("NOT_CONNECTED", "Lensing engine not connected"))
            }
            return
        }
        val subDispatcher = dispatcher ?: connection.createDispatcher { }.also { dispatcher = it }

        val answers = java.util.concurrent.ConcurrentHashMap<String, PaymentResult>()
        val inbox = connection.createInbox()
        val subscription = try {
            subDispatcher.subscribe(inbox) { msg ->
                // Server answers 503 "no responders" on the inbox when no terminal is subscribed.
                if (msg.isStatusMessage || msg.data == null || msg.data.isEmpty()) {
                    Log.d(TAG, "Status query ${query.queryId}: inbox status ${msg.status?.code}")
                    return@subscribe
                }
                val answer = runCatching { PaymentResult.fromJson(String(msg.data, Charsets.UTF_8)) }
                    .getOrNull() ?: return@subscribe
                if (!answer.orderId.equals(query.orderId, ignoreCase = true)) return@subscribe
                val answeredQuery = answer.metadata[StatusQueryResult.META_QUERY_ID]
                if (answeredQuery != null && answeredQuery != query.queryId) return@subscribe
                val key = "${answer.terminalId}|${answer.orderId}|${answer.attemptId}"
                if (answers.putIfAbsent(key, answer) != null) return@subscribe
                PaymentResultDispatcher.deliver(
                    answer,
                    PaymentResultSource.NATS_INBOUND,
                    publishNats = false,
                    dispatchTerminal = false
                )
                mainScope.launch { callback.onAnswer(answer) }
            }
        } catch (e: Exception) {
            mainScope.launch {
                callback.onError(POSRouterError("SUBSCRIBE_FAILED", e.message ?: "Failed to subscribe query inbox"))
            }
            return
        }

        val subject = LensingSubjects.querySubject(query.subjectScope())
        try {
            connection.publish(subject, inbox, query.toJsonString().toByteArray(Charsets.UTF_8))
            Log.i(TAG, "Status query ${query.queryId} published on $subject order=${query.orderId}")
        } catch (e: Exception) {
            runCatching { subDispatcher.unsubscribe(subscription) }
            mainScope.launch {
                callback.onError(POSRouterError("PUBLISH_FAILED", e.message ?: "Failed to publish status query"))
            }
            return
        }

        mainScope.launch {
            delay(timeoutMs)
            runCatching { subDispatcher.unsubscribe(subscription) }
            val collected = answers.values.sortedBy {
                it.metadata[StatusQueryResult.META_FINALIZED_AT]?.toLongOrNull() ?: 0L
            }
            Log.i(TAG, "Status query ${query.queryId} complete: ${collected.size} answer(s)")
            callback.onComplete(StatusQueryResult(query.queryId, query.orderId, collected))
        }
    }

    /** Initiator must listen on the pay wire namespace (V1.6 subject) for remote `.result`. */
    private fun ensureSubscriptionsForWire(wire: WirePaymentRequest) {
        val scope = LensingSubjectScope.fromWire(wire)
        val key = resultScopeKey(scope)
        if (!subscribedResultScopes.add(key)) return
        val connection = natsConnection ?: return
        val subDispatcher = dispatcher ?: connection.createDispatcher { }.also { dispatcher = it }
        subDispatcher.subscribe(LensingSubjects.resultSubject(scope)) { msg ->
            handleIncomingResult(String(msg.data, Charsets.UTF_8))
        }
        // Initiator also listens for the terminal's "claimed" so it can tell an online terminal (claims
        // within ~1s of receiving the pay) from an offline one (core NATS: never delivered, never claimed).
        subDispatcher.subscribe(LensingSubjects.claimedSubject(scope)) { msg ->
            PaymentClaim.fromJson(String(msg.data, Charsets.UTF_8))?.let { claim ->
                PaymentClaimRegistry.markClaimed(claim)
                PaymentAttemptRegistry.callbackFor(claim.terminalId, claim.orderId, claim.attemptId)
                    ?.onClaimed(claim.orderId, claim.attemptId)
            }
        }
        Log.i(TAG, "Subscribed result + claimed subjects for initiator scope $key")
    }

    private fun resultScopeKey(scope: LensingSubjectScope): String =
        LensingSubjects.resultSubject(scope)

    private fun handleIncomingResult(json: String) {
        try {
            val result = PaymentResult.fromJson(json)
            if (PaymentResultDispatcher.deliver(
                    result,
                    PaymentResultSource.NATS_INBOUND,
                    publishNats = false,
                    dispatchTerminal = false
                )
            ) {
                Log.i(TAG, "Payment result handled from NATS order=${result.orderId} attempt=${result.attemptId}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring unparseable result payload", e)
        }
    }

    private fun handleIncomingVoid(json: String) {
        val voidReq = PaymentVoidRequest.fromJson(json) ?: run {
            Log.w(TAG, "Ignoring unparseable void payload")
            return
        }

        if (PaymentAttemptRegistry.hasInitiatorCallback(
                voidReq.terminalId,
                voidReq.orderId,
                voidReq.attemptId
            )
        ) {
            Log.i(
                TAG,
                "Void ignored on initiator device for order ${voidReq.orderId} attempt ${voidReq.attemptId}"
            )
            return
        }

        if (VoidedAttemptRegistry.isVoided(voidReq.terminalId, voidReq.orderId, voidReq.attemptId)) {
            Log.d(TAG, "Void ignored: attempt already voided order=${voidReq.orderId}")
            return
        }

        val session = PaymentAttemptRegistry.lookup(
            PaymentAttemptKey(voidReq.terminalId, voidReq.orderId, voidReq.attemptId)
        ) ?: PaymentAttemptRegistry.lookupOpenByOrder(voidReq.terminalId, voidReq.orderId)

        VoidedAttemptRegistry.mark(voidReq.terminalId, voidReq.orderId, voidReq.attemptId)
        PaymentAttemptRegistry.close(voidReq.terminalId, voidReq.orderId, voidReq.attemptId)
        PaymentClaimRegistry.releaseClaim(voidReq.terminalId, voidReq.orderId, voidReq.attemptId)

        // 真停硬件 + 等真实最终态：收到 NATS void → 拉起收单端 ezypos://void 停 NFC/EMV（规范 level-1 §5.3——
        // NATS void 只是跨设备回执，停硬件必须另发本 deeplink；否则读卡器仍武装、顾客贴卡会真扣款=误扣/掉单）。
        // 能拉起收单端时不再「立刻乐观合成 CANCELLED」——让收单端回真实最终态（正常 CANCEL；竞态下 APPROVED=钱真动了）
        // 作为结果；给 VOID_ACK_FALLBACK_MS 时间，到点仍无结果才合成 CANCELLED（结果去重保证真实结果先到就胜出）。
        // 这笔单本终端是否真启动过 acquirer（card/QR 经 launchPendingLocalPay，Skyzer 经 markLocalAcquirerLaunched）。
        // 没启动=还停在选择页：没有任何收单端会回真实最终态，等那 8 秒纯属白等（「选择页取消很慢」的根因）。
        val acquirerLaunched = LocalAcquirerLaunchRegistry.isLaunched(voidReq.terminalId, voidReq.orderId) ||
            (runCatching { com.posrouter.POSRouter.hostAcquirerHoldsOrder?.invoke(voidReq.orderId) }.getOrNull() == true)
        LocalAcquirerLaunchRegistry.clear(voidReq.terminalId, voidReq.orderId)
        val ctx = LensingContextHolder.applicationContext
        val cfg = LensingContextHolder.config
        if (ctx != null && cfg != null) {
            val routing = AcquirerRegistry.resolve(cfg, session?.attemptCode)
            // 宿主自己负责停这笔的收单端（如 Skyzer：没有外部取消命令，发 ezypos://void 只会把 EzyPay 拉到前台盖住
            // Skyzer 在途交易）→ 不发停止 deeplink，照样只等真实最终态。
            val hostStops = acquirerLaunched &&
                (runCatching { com.posrouter.POSRouter.hostStopsAcquirer?.invoke(voidReq.orderId) }.getOrNull() == true)
            mainScope.launch {
                // 不论启动与否都先发停止 deeplink（乐观、便宜；若 acquirer 其实刚起也能收到停止），差别只在要不要等。
                val r = if (hostStops) null
                    else LocalAcquirerLauncher.launchVoid(ctx, cfg, routing, voidReq.orderId, voidReq.attemptId, voidReq.reason)
                if (acquirerLaunched) {
                    // 确有 acquirer 在跑：只认它回的真实最终态。窗口到了仍静默（或停止 deeplink 都没发出去），不合成
                    // CANCELLED——那会抢占去重账本、把随后真到的 APPROVED 挡掉；交给宿主去问收单端/网关，原样回传。
                    if (r == null) {
                        Log.i(TAG, "Void: host stops the acquirer itself for order ${voidReq.orderId}; no ezypos stop sent; awaiting real outcome")
                    } else {
                        Log.i(TAG, "Void: acquirer stop (${r.method}, sent=${r.success}) for order ${voidReq.orderId}; awaiting real outcome")
                    }
                    delay(VOID_ACK_FALLBACK_MS)
                    if (!PaymentResultLedger.isDelivered(voidReq.terminalId, voidReq.orderId, voidReq.attemptId)) {
                        // The void itself is a fact (posrouter received it) — tell the terminal app so it can leave the
                        // order (Fable B-H1); the payment outcome is NOT invented: the host asks the acquirer.
                        TerminalEventDispatcher.dispatchRemotePaymentVoided(voidReq.orderId, voidReq.attemptId, "Voided by initiator")
                        val handler = com.posrouter.POSRouter.unresolvedAcquirerOrderHandler
                        Log.w(TAG, "Void: acquirer silent for order ${voidReq.orderId} — ${if (handler != null) "asking host to resolve" else "no resolver; left without an outcome"}")
                        handler?.invoke(voidReq.orderId)
                    }
                } else {
                    // 没启动过 acquirer（还在选择页）或停止启动失败：没人会回真结果 → 立刻合成 CANCELLED，不白等 8 秒。
                    Log.i(TAG, "Void: no acquirer running for order ${voidReq.orderId} — cancel happened on the kiosk picker, acknowledging it")
                    acknowledgeInitiatorVoid(voidReq, session)
                }
            }
        } else {
            acknowledgeInitiatorVoid(voidReq, session) // 无 context/config → 立刻合成
        }
    }

    internal fun hostRefundRequest(wire: WireRefundRequest) = com.posrouter.RemotePaymentRequest(
        orderId = wire.orderId,
        amountCents = wire.amount,
        currency = wire.currency,
        remark = "Refund",
        method = null, // stays null: a terminal must never read a refund as a purchase
        metadata = buildMap {
            put(com.posrouter.RemotePaymentRequest.META_OPERATION, com.posrouter.RemotePaymentRequest.OPERATION_REFUND)
            put(com.posrouter.RemotePaymentRequest.META_ATTEMPT_ID, wire.attemptId)
            put(com.posrouter.RemotePaymentRequest.META_HOST_RUNS, "true")
            put(com.posrouter.RemotePaymentRequest.META_RECEIVED_AT, System.currentTimeMillis().toString())
            wire.method?.takeIf { it.isNotBlank() }?.let { put(com.posrouter.RemotePaymentRequest.META_REFUND_METHOD, it) }
        }
    )

    private fun handleIncomingRefund(json: String) {
        val wire = WireRefundRequest.fromJson(json) ?: run {
            Log.w(TAG, "Ignoring unparseable refund payload")
            return
        }

        val context = LensingContextHolder.applicationContext ?: return
        val config = LensingContextHolder.config ?: return

        // The acquirer that took the sale must be the one that refunds it. Only the host knows (it recorded the sale).
        val decision = runCatching { com.posrouter.POSRouter.hostDecidesRefund?.invoke(wire.orderId, wire.attemptId, wire.method) }
            .onFailure { Log.w(TAG, "Host could not decide refund ${wire.orderId}", it) }
            .getOrNull() ?: com.posrouter.HostRefundDecision.SdkRuns
        when (decision) {
            com.posrouter.HostRefundDecision.HostRuns -> {
                Log.i(TAG, "Refund handed to the host for order ${wire.orderId} attempt ${wire.attemptId} method=${wire.method}")
                mainScope.launch {
                    TerminalEventDispatcher.dispatchRemotePaymentReceived(hostRefundRequest(wire))
                }
                return
            }
            com.posrouter.HostRefundDecision.Ignore -> {
                Log.w(TAG, "Refund for order ${wire.orderId} attempt ${wire.attemptId} is already running — ignored")
                return
            }
            is com.posrouter.HostRefundDecision.Refuse -> {
                Log.w(TAG, "Refund refused by the host for order ${wire.orderId} attempt ${wire.attemptId}: ${decision.message}")
                com.posrouter.POSRouter.publishRefundResult(
                    PaymentResult(
                        terminalId = wire.terminalId, status = com.posrouter.PaymentStatus.ERROR, transactionId = null,
                        amount = 0L, currency = wire.currency, message = decision.message,
                        orderId = wire.orderId, attemptId = wire.attemptId, subMerchantId = wire.subMerchantId
                    )
                )
                return
            }
            com.posrouter.HostRefundDecision.SdkRuns -> Unit
        }

        val routing = AcquirerRegistry.resolve(config, wire.attemptCode)

        if (!LocalReachabilityCache.shouldTryLocal(routing.code)) {
            Log.d(TAG, "Refund received on NATS but local acquirer ${routing.code} cached unreachable")
            return
        }

        mainScope.launch {
            TerminalEventDispatcher.dispatchRemotePaymentReceived(
                com.posrouter.RemotePaymentRequest(
                    orderId = wire.orderId,
                    amountCents = wire.amount,
                    currency = wire.currency,
                    remark = "Refund",
                    method = null,
                    metadata = mapOf(
                        com.posrouter.RemotePaymentRequest.META_OPERATION to
                            com.posrouter.RemotePaymentRequest.OPERATION_REFUND,
                        com.posrouter.RemotePaymentRequest.META_ATTEMPT_ID to wire.attemptId
                    )
                )
            )

            // Responder side: remember this refund's amount/currency, keyed by
            // (terminalId, orderId, attemptId), BEFORE launching. The acquirer refund deeplink
            // callback carries neither amount nor currency, so AcquirerCallbackParser.parseRefundCallback
            // reads them back from here; without this entry the executor publishes a NATS result with
            // amount 0 and the settings currency (the initiator then records the refund as 0 — see the
            // screenshot of lensing.*.result amount:0). The initiator stores its own entry in
            // dispatchRefund; the executor is a different process (e.g. the kiosk) and had none, which is
            // why remote refunds lost the amount. The callback is a no-op: this device only executes and
            // relays over NATS (publishPaymentResult), and PaymentResultDispatcher publishes to NATS even
            // when this local "delivery" fires. The entry is removed when the result dispatches
            // (RefundAttemptRegistry.deliverCallback) or on launch failure just below.
            RefundAttemptRegistry.store(wire, RefundResponderNoopCallback)

            val launch = LocalAcquirerLauncher.launchRefund(context, config, routing, wire)
            if (!launch.success) {
                RefundAttemptRegistry.close(wire)
                TerminalEventDispatcher.dispatchRemotePaymentLaunchFailed(
                    wire.orderId,
                    "Could not launch local acquirer refund"
                )
                Log.w(TAG, "Terminal-side local refund launch failed for order ${wire.orderId}")
            } else {
                Log.i(TAG, "Terminal-side refund launched (${launch.method}) for order ${wire.orderId}")
            }
        }
    }

    private fun handleIncomingPay(json: String) {
        val wire = WirePaymentRequest.fromJson(json) ?: run {
            Log.w(TAG, "Ignoring unparseable pay payload")
            return
        }

        if (PaymentAttemptRegistry.hasInitiatorCallback(wire)) {
            Log.i(
                TAG,
                "Pay ignored on initiator device for order ${wire.orderId} attempt ${wire.attemptId}"
            )
            return
        }

        if (PaymentClaimRegistry.isClaimed(wire.terminalId, wire.orderId, wire.attemptId)) {
            Log.i(TAG, "Pay ignored: order ${wire.orderId} attempt ${wire.attemptId} already claimed")
            return
        }

        if (VoidedAttemptRegistry.isVoided(wire.terminalId, wire.orderId, wire.attemptId)) {
            Log.i(TAG, "Pay ignored: order ${wire.orderId} attempt ${wire.attemptId} already voided")
            return
        }

        val context = LensingContextHolder.applicationContext ?: return
        val config = LensingContextHolder.config ?: return
        val routing = AcquirerRegistry.resolve(config, wire.attemptCode)

        mainScope.launch {
            if (PaymentClaimRegistry.isClaimed(wire.terminalId, wire.orderId, wire.attemptId)) {
                Log.i(TAG, "Pay aborted before launch: order ${wire.orderId} attempt ${wire.attemptId} claimed")
                return@launch
            }
            if (!PaymentClaimRegistry.tryAcquireClaim(wire.terminalId, wire.orderId, wire.attemptId)) {
                Log.i(TAG, "Pay aborted: failed to acquire claim for order ${wire.orderId}")
                return@launch
            }

            publishClaimed(wire)

            PaymentAttemptRegistry.store(wire, callback = null)

            TerminalEventDispatcher.dispatchRemotePaymentReceived(
                com.posrouter.RemotePaymentRequest(
                    orderId = wire.orderId,
                    amountCents = wire.amount,
                    currency = wire.currency,
                    remark = wire.remark,
                    method = wire.method,
                    metadata = wire.metadata
                )
            )

            // One owner per remote pay: when a terminal app listens for remote payments it launches
            // the acquirer itself (method picker, fixed methods, Skyzer alike) and relays the result.
            // Launching here as well opened the acquirer twice for the same order, and the extra
            // instance answered CANCEL before the card was even presented.
            if (TerminalEventDispatcher.appOwnsAcquirerLaunch() ||
                PaymentRequest.requiresTerminalMethodSelection(wire.method) ||
                wire.method.equals(METHOD_SKYZER, ignoreCase = true)
            ) {
                Log.i(TAG, "Pay delegated to terminal app for order ${wire.orderId} method=${wire.method}")
                return@launch
            }

            if (!LocalReachabilityCache.shouldTryLocal(routing.code)) {
                Log.d(TAG, "Pay received on NATS but local acquirer ${routing.code} cached unreachable")
                PaymentAttemptRegistry.close(wire.terminalId, wire.orderId, wire.attemptId)
                PaymentClaimRegistry.releaseClaim(wire.terminalId, wire.orderId, wire.attemptId)
                TerminalEventDispatcher.dispatchRemotePaymentLaunchFailed(
                    wire.orderId,
                    "Could not launch local acquirer"
                )
                return@launch
            }

            val launch = LocalAcquirerLauncher.launchPay(context, config, routing, wire)
            if (!launch.success) {
                PaymentAttemptRegistry.close(wire.terminalId, wire.orderId, wire.attemptId)
                PaymentClaimRegistry.releaseClaim(wire.terminalId, wire.orderId, wire.attemptId)
                TerminalEventDispatcher.dispatchRemotePaymentLaunchFailed(
                    wire.orderId,
                    "Could not launch local acquirer"
                )
                Log.w(TAG, "Terminal-side local pay launch failed for order ${wire.orderId}")
            } else {
                Log.i(TAG, "Terminal-side pay launched (${launch.method}) for order ${wire.orderId}")
            }
        }
    }

    private fun publishToSubject(subject: String, payload: String) {
        val connection = natsConnection ?: return
        try {
            connection.publish(subject, payload.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to publish to $subject", e)
        }
    }

    private fun flushFallbackQueue() {
        val connection = natsConnection ?: return
        while (true) {
            val queued = fallbackQueue.poll() ?: break
            try {
                PaymentAttemptRegistry.store(queued.request, queued.callback)
                connection.publish(queued.subject, queued.payload)
            } catch (_: Exception) {
                PaymentAttemptRegistry.close(
                    queued.request.terminalId,
                    queued.request.orderId,
                    queued.request.attemptId
                )
                fallbackQueue.add(queued)
                break
            }
        }
    }

    private data class QueuedMessage(
        val subject: String,
        val payload: ByteArray,
        val request: WirePaymentRequest,
        val callback: POSRouterCallback
    )

    /**
     * Placeholder callback for refunds this device only *executes* (received over NATS in
     * [handleIncomingRefund]). The real outcome is published back to the initiator over NATS, not
     * delivered to a local callback, so there is nothing to do here — the entry exists only so
     * [AcquirerCallbackParser.parseRefundCallback] can read the amount/currency back.
     */
    private object RefundResponderNoopCallback : POSRouterCallback {
        override fun onResult(result: com.posrouter.PaymentResult) = Unit
        override fun onError(error: POSRouterError) = Unit
    }
}
