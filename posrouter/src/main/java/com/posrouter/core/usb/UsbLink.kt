package com.posrouter.core.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Point-to-point USB transport between a POS (USB host, e.g. SUNMI D3) and a payment terminal running
 * the POSRouter Kiosk (Android Open Accessory, e.g. SUNMI P3). It carries the exact same subject/payload
 * pairs the engine would publish on NATS, so pay / claimed / result / void / refund / query keep one code
 * path and one set of dedupe rules — only the pipe differs.
 *
 * Host: a connected Android device is switched into accessory mode (AOA control requests 51/52/53),
 * re-enumerates as 18D1:2D0x, and is then opened with its two bulk endpoints.
 * Accessory: the terminal opens the [UsbAccessory] whose manufacturer/model match ours.
 *
 * Link is "up" only after the peer's hello arrives; a peer silent for [PEER_SILENT_MS] (pings every
 * [PING_MS]) or a detach closes it.
 */
internal object UsbLink {
    private const val TAG = "POSRouter.UsbLink"

    const val AOA_MANUFACTURER = "POSRouter"
    const val AOA_MODEL = "USBLink"
    private const val AOA_DESCRIPTION = "POSRouter USB card terminal link"
    private const val AOA_VERSION = "1"
    private const val AOA_URI = "https://posrouter.com"
    private const val AOA_SERIAL = "posrouter-usb-link"

    private const val GOOGLE_VID = 0x18D1
    private const val AOA_GET_PROTOCOL = 51
    private const val AOA_SEND_STRING = 52
    private const val AOA_START = 53

    private const val ACTION_PERMISSION = "com.posrouter.usb.USB_PERMISSION"
    private const val PREFS = "posrouter_usb_link"
    private const val PREF_REMEMBERED = "remembered_devices"

    private const val PING_MS = 2_000L
    private const val PEER_SILENT_MS = 7_000L
    private const val SCAN_MS = 5_000L
    private const val SWITCH_RETRY_MS = 15_000L
    private const val CHUNK = 16 * 1024

    enum class Role { HOST, ACCESSORY }

    data class Snapshot(
        val enabled: Boolean,
        val role: Role?,
        val connected: Boolean,
        val peerTunnel: Boolean,
        val peerNamespace: String?,
        val detail: String
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var role: Role? = null
    @Volatile private var localNamespace: String? = null
    @Volatile private var session: Session? = null
    @Volatile private var detail: String = "Disabled"
    @Volatile private var onFrame: ((subject: String, replyTo: String?, payload: String) -> Unit)? = null
    @Volatile private var onLinkChanged: (() -> Unit)? = null
    @Volatile private var lastScanAt = 0L

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdog: Job? = null
    private var receiverRegistered = false
    private val permissionAsked = ConcurrentHashMap.newKeySet<String>()
    private val switchAttemptAt = ConcurrentHashMap<String, Long>()

    // ---------------------------------------------------------------- public (SDK-internal) API

    fun start(
        context: Context,
        role: Role,
        namespace: String?,
        onFrame: (subject: String, replyTo: String?, payload: String) -> Unit,
        onLinkChanged: () -> Unit
    ) {
        synchronized(lock) {
            val ctx = context.applicationContext
            appContext = ctx
            this.onFrame = onFrame
            this.onLinkChanged = onLinkChanged
            if (this.role != role) {
                closeSession("role changed")
                this.role = role
            }
            if (localNamespace != namespace) {
                localNamespace = namespace
                // Peer routes by our namespace (it arrived in our hello) — re-announce on the open session.
                session?.write(UsbFrameCodec.hello(roleName(role), namespace, UsbTunnel.acceptsTunnels))
            }
            if (session == null) detail = if (role == Role.HOST) "Waiting for USB terminal" else "Waiting for USB POS"
            registerReceiver(ctx)
            if (watchdog?.isActive != true) watchdog = scope.launch { watchdogLoop() }
        }
        scope.launch { scan(manual = false) }
    }

    fun stop() {
        synchronized(lock) {
            closeSession("disabled")
            role = null
            detail = "Disabled"
            watchdog?.cancel()
            watchdog = null
        }
    }

    fun isUp(): Boolean = session?.let { !it.closed && it.peerHello } == true

    /** True when the link is up and the peer announced exactly [namespace] (same acquirer/MID/sub/TID lane). */
    fun servesNamespace(namespace: String): Boolean =
        session?.let { !it.closed && it.peerHello && it.peerNamespace == namespace } == true

    /** Link up and the peer offered to relay TCP for us (it has a tunnel allow-list). */
    fun peerAcceptsTunnel(): Boolean = session?.let { !it.closed && it.peerHello && it.peerTunnel } == true

    /** Raw control/tunnel frame; false when the link is not up. */
    fun sendFrame(body: JSONObject): Boolean {
        val s = session ?: return false
        if (s.closed || !s.peerHello) return false
        val ok = s.write(UsbFrameCodec.encode(body))
        if (!ok) closeSession("write failed")
        return ok
    }

    fun send(subject: String, replyTo: String?, payload: String): Boolean {
        val s = session ?: return false
        if (s.closed || !s.peerHello) return false
        val ok = s.write(UsbFrameCodec.msg(subject, replyTo, payload))
        if (!ok) closeSession("write failed")
        return ok
    }

    /** Host: also tries devices we have never switched before (asks for USB permission). */
    fun connectNow() {
        scope.launch { scan(manual = true) }
    }

    fun snapshot(): Snapshot {
        val s = session
        return Snapshot(
            enabled = role != null,
            role = role,
            connected = isUp(),
            peerTunnel = peerAcceptsTunnel(),
            peerNamespace = s?.peerNamespace,
            detail = detail
        )
    }

    /** Called by the attach activities (system already granted permission when it launched them). */
    fun onAttachIntent() {
        scope.launch { scan(manual = false) }
    }

    /**
     * Only the role this app plays gets a USB attach intent-filter: a host app must not claim the
     * accessory (and vice versa), and nothing claims USB at all while the link is off.
     */
    fun configureComponents(context: Context, enabled: Boolean, terminalMode: Boolean) {
        val pm = context.packageManager
        fun set(cls: String, on: Boolean) {
            val cn = ComponentName(context.packageName, cls)
            val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            runCatching {
                if (pm.getComponentEnabledSetting(cn) != want) {
                    pm.setComponentEnabledSetting(cn, want, PackageManager.DONT_KILL_APP)
                }
            }.onFailure { Log.w(TAG, "toggle $cls failed", it) }
        }
        set("com.posrouter.usb.UsbHostAttachActivity", enabled && !terminalMode)
        set("com.posrouter.usb.UsbAccessoryAttachActivity", enabled && terminalMode)
    }

    // ---------------------------------------------------------------- scanning

    private fun scan(manual: Boolean) {
        val r = role ?: return
        val ctx = appContext ?: return
        if (session != null) return
        lastScanAt = SystemClock.elapsedRealtime()
        val um = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: run {
            detail = "USB not available on this device"
            return
        }
        try {
            if (r == Role.HOST) scanHost(ctx, um, manual) else scanAccessory(ctx, um)
        } catch (e: Exception) {
            Log.w(TAG, "scan failed", e)
            detail = "USB scan failed: ${e.message}"
        }
    }

    private fun scanHost(ctx: Context, um: UsbManager, manual: Boolean) {
        val devices = um.deviceList.values.toList()
        devices.firstOrNull { isAccessoryMode(it) }?.let { dev ->
            if (um.hasPermission(dev)) openHost(um, dev) else askPermission(ctx, um, dev)
            return
        }
        val remembered = remembered(ctx)
        val candidates = devices.filter { isSwitchCandidate(it) }
        if (candidates.isEmpty()) {
            detail = "No USB terminal connected"
            return
        }
        var tried = false
        for (dev in candidates) {
            val known = deviceKey(dev) in remembered || looksLikeAndroid(dev)
            if (!manual && !known) continue
            tried = true
            if (!um.hasPermission(dev)) {
                askPermission(ctx, um, dev)
                continue
            }
            val last = switchAttemptAt[dev.deviceName] ?: 0L
            if (!manual && SystemClock.elapsedRealtime() - last < SWITCH_RETRY_MS) continue
            switchAttemptAt[dev.deviceName] = SystemClock.elapsedRealtime()
            switchToAccessory(ctx, um, dev)
        }
        if (!tried) detail = "No USB terminal connected (tap Connect to try other USB devices)"
    }

    private fun scanAccessory(ctx: Context, um: UsbManager) {
        val acc = um.accessoryList?.firstOrNull { it.manufacturer == AOA_MANUFACTURER && it.model == AOA_MODEL }
        if (acc == null) {
            detail = "Waiting for USB POS"
            return
        }
        if (!um.hasPermission(acc)) {
            askPermission(ctx, um, acc)
            return
        }
        val pfd = um.openAccessory(acc) ?: run {
            detail = "Could not open USB accessory"
            return
        }
        openSession(AccessorySession(pfd))
    }

    private fun isAccessoryMode(d: UsbDevice) = d.vendorId == GOOGLE_VID && d.productId in 0x2D00..0x2D05

    /** Not hubs, not devices whose every interface is a plain peripheral class (HID, printer, audio, storage, CDC, video). */
    private fun isSwitchCandidate(d: UsbDevice): Boolean {
        if (isAccessoryMode(d)) return false
        if (d.deviceClass == UsbConstants.USB_CLASS_HUB) return false
        val plain = setOf(
            UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_HID,
            UsbConstants.USB_CLASS_PRINTER, UsbConstants.USB_CLASS_MASS_STORAGE, UsbConstants.USB_CLASS_CDC_DATA,
            UsbConstants.USB_CLASS_VIDEO, UsbConstants.USB_CLASS_HUB
        )
        if (d.interfaceCount == 0) return true
        return (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass !in plain }
    }

    /** Android phones/terminals expose MTP (FF/FF/00), PTP (06/01/01) or ADB (FF/42/01). */
    private fun looksLikeAndroid(d: UsbDevice): Boolean =
        (0 until d.interfaceCount).map { d.getInterface(it) }.any { i ->
            (i.interfaceClass == 0xFF && i.interfaceSubclass == 0xFF && i.interfaceProtocol == 0x00) ||
                (i.interfaceClass == 0x06 && i.interfaceSubclass == 0x01 && i.interfaceProtocol == 0x01) ||
                (i.interfaceClass == 0xFF && i.interfaceSubclass == 0x42 && i.interfaceProtocol == 0x01)
        }

    private fun switchToAccessory(ctx: Context, um: UsbManager, dev: UsbDevice) {
        val name = label(dev)
        val conn = um.openDevice(dev) ?: run {
            detail = "$name: could not open"
            return
        }
        try {
            val buf = ByteArray(2)
            val r = conn.controlTransfer(UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR, AOA_GET_PROTOCOL, 0, 0, buf, 2, 1000)
            val proto = if (r >= 2) (buf[0].toInt() and 0xff) or ((buf[1].toInt() and 0xff) shl 8) else 0
            if (proto < 1) {
                detail = "$name is not an Android terminal (no accessory support)"
                Log.i(TAG, "AOA not supported by $name (r=$r)")
                return
            }
            val strings = listOf(AOA_MANUFACTURER, AOA_MODEL, AOA_DESCRIPTION, AOA_VERSION, AOA_URI, AOA_SERIAL)
            strings.forEachIndexed { index, s ->
                val b = (s + "\u0000").toByteArray(Charsets.UTF_8)
                conn.controlTransfer(UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR, AOA_SEND_STRING, 0, index, b, b.size, 1000)
            }
            conn.controlTransfer(UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR, AOA_START, 0, 0, null, 0, 1000)
            remember(ctx, deviceKey(dev))
            detail = "Switching $name to terminal link mode…"
            Log.i(TAG, "AOA start sent to $name (protocol $proto)")
        } finally {
            conn.close()
        }
    }

    private fun openHost(um: UsbManager, dev: UsbDevice) {
        val conn = um.openDevice(dev) ?: run {
            detail = "Could not open USB terminal"
            return
        }
        var intf: UsbInterface? = null
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until dev.interfaceCount) {
            val f = dev.getInterface(i)
            var inE: UsbEndpoint? = null
            var outE: UsbEndpoint? = null
            for (e in 0 until f.endpointCount) {
                val ep = f.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inE = ep else outE = ep
            }
            if (inE != null && outE != null) { intf = f; epIn = inE; epOut = outE; break }
        }
        if (intf == null || epIn == null || epOut == null || !conn.claimInterface(intf, true)) {
            conn.close()
            detail = "USB terminal has no usable link interface"
            return
        }
        openSession(HostSession(dev.deviceName, conn, intf, epIn, epOut))
    }

    private fun askPermission(ctx: Context, um: UsbManager, dev: UsbDevice) {
        if (!permissionAsked.add("dev:" + dev.deviceName)) return
        detail = "Waiting for USB permission (${label(dev)})"
        um.requestPermission(dev, permissionIntent(ctx))
    }

    private fun askPermission(ctx: Context, um: UsbManager, acc: UsbAccessory) {
        if (!permissionAsked.add("acc")) return
        detail = "Waiting for USB permission"
        um.requestPermission(acc, permissionIntent(ctx))
    }

    private fun permissionIntent(ctx: Context): PendingIntent {
        val intent = Intent(ACTION_PERMISSION).setPackage(ctx.packageName)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(ctx, 0x5B1, intent, flags)
    }

    private fun registerReceiver(ctx: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_PERMISSION -> {
                        permissionAsked.clear()
                        scope.launch { scan(manual = false) }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                        dev?.deviceName?.let { permissionAsked.remove("dev:$it"); switchAttemptAt.remove(it) }
                        val s = session
                        if (s is HostSession && dev != null && s.deviceName == dev.deviceName) closeSession("terminal unplugged")
                    }
                    UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                        permissionAsked.remove("acc")
                        if (session is AccessorySession) closeSession("POS unplugged")
                    }
                    else -> scope.launch { scan(manual = false) }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, filter)
        }
        receiverRegistered = true
    }

    // ---------------------------------------------------------------- sessions

    private fun openSession(s: Session) {
        synchronized(lock) {
            if (session != null) {
                s.close()
                return
            }
            session = s
        }
        detail = "USB connected, waiting for peer…"
        Log.i(TAG, "USB session opened (${s.javaClass.simpleName})")
        thread(name = "posrouter-usb-read", isDaemon = true) { readLoop(s) }
        if (!s.write(UsbFrameCodec.hello(roleName(role), localNamespace, UsbTunnel.acceptsTunnels))) closeSession("hello write failed")
    }

    private fun readLoop(s: Session) {
        val buf = ByteArray(CHUNK)
        val decoder = UsbFrameCodec.Decoder()
        try {
            while (!s.closed) {
                val n = s.read(buf)
                if (n < 0) break
                if (n == 0) continue
                s.lastRx = SystemClock.elapsedRealtime()
                decoder.feed(buf, n) { handleFrame(s, it) }
            }
        } catch (e: Exception) {
            if (!s.closed) Log.w(TAG, "USB read ended", e)
        } finally {
            if (session === s) closeSession("link closed")
        }
    }

    private fun handleFrame(s: Session, f: JSONObject) {
        when (f.optString("t")) {
            "hello" -> {
                val first = !s.peerHello
                s.peerNamespace = f.optString("ns").ifBlank { null }
                s.peerTunnel = f.optBoolean("tunnel", false)
                s.peerHello = true
                detail = "Connected" + (s.peerNamespace?.let { " · ${it.substringAfterLast('.')}" } ?: "")
                Log.i(TAG, "USB peer hello role=${f.optString("role")} ns=${s.peerNamespace}")
                if (first) onLinkChanged?.invoke()
            }
            "ping" -> Unit
            "topen", "topened", "tfail", "tdata", "tclose" -> if (s.peerHello) UsbTunnel.onFrame(f.optString("t"), f)
            "msg" -> {
                if (!s.peerHello) return
                val subject = f.optString("s")
                if (subject.isBlank()) return
                val replyTo = if (f.has("r")) f.optString("r").ifBlank { null } else null
                runCatching { onFrame?.invoke(subject, replyTo, f.optString("d")) }
                    .onFailure { Log.w(TAG, "USB frame handler failed for $subject", it) }
            }
        }
    }

    private fun closeSession(reason: String) {
        val s: Session
        synchronized(lock) {
            s = session ?: return
            session = null
        }
        val wasUp = s.peerHello
        s.close()
        UsbTunnel.onLinkDown()
        detail = if (role == null) "Disabled" else "Disconnected ($reason)"
        Log.i(TAG, "USB session closed: $reason")
        if (wasUp) onLinkChanged?.invoke()
    }

    private suspend fun watchdogLoop() {
        while (scope.isActive && role != null) {
            delay(1_000L)
            val now = SystemClock.elapsedRealtime()
            val s = session
            if (s != null) {
                if (now - s.lastRx > PEER_SILENT_MS) {
                    closeSession("peer silent")
                    continue
                }
                if (now - s.lastPing >= PING_MS) {
                    s.lastPing = now
                    if (!s.write(UsbFrameCodec.ping())) closeSession("ping failed")
                }
            } else if (now - lastScanAt >= SCAN_MS) {
                scan(manual = false)
            }
        }
    }

    private abstract class Session {
        @Volatile var closed = false
        @Volatile var peerHello = false
        @Volatile var peerNamespace: String? = null
        @Volatile var peerTunnel = false
        @Volatile var lastRx = SystemClock.elapsedRealtime()
        @Volatile var lastPing = 0L
        private val writeLock = Any()

        fun write(bytes: ByteArray): Boolean = synchronized(writeLock) {
            if (closed) return false
            try { writeRaw(bytes) } catch (e: Exception) { Log.w(TAG, "USB write failed", e); false }
        }

        /** Bytes read, 0 = nothing yet (timeout), -1 = end of stream. */
        abstract fun read(buf: ByteArray): Int
        protected abstract fun writeRaw(bytes: ByteArray): Boolean
        protected abstract fun closeRaw()

        fun close() {
            if (closed) return
            closed = true
            runCatching { closeRaw() }
        }
    }

    private class HostSession(
        val deviceName: String,
        private val conn: UsbDeviceConnection,
        private val intf: UsbInterface,
        private val epIn: UsbEndpoint,
        private val epOut: UsbEndpoint
    ) : Session() {
        // bulkTransfer returns -1 for both timeout and error; liveness comes from pings + detach instead.
        override fun read(buf: ByteArray): Int = conn.bulkTransfer(epIn, buf, buf.size, 1_000).coerceAtLeast(0)

        override fun writeRaw(bytes: ByteArray): Boolean {
            var off = 0
            while (off < bytes.size) {
                val n = minOf(CHUNK, bytes.size - off)
                val w = conn.bulkTransfer(epOut, bytes, off, n, 3_000)
                if (w <= 0) return false
                off += w
            }
            return true
        }

        override fun closeRaw() {
            runCatching { conn.releaseInterface(intf) }
            conn.close()
        }
    }

    private class AccessorySession(private val pfd: ParcelFileDescriptor) : Session() {
        private val input = FileInputStream(pfd.fileDescriptor)
        private val output = FileOutputStream(pfd.fileDescriptor)

        override fun read(buf: ByteArray): Int = input.read(buf)

        override fun writeRaw(bytes: ByteArray): Boolean {
            var off = 0
            while (off < bytes.size) {
                val n = minOf(CHUNK, bytes.size - off)
                output.write(bytes, off, n)
                off += n
            }
            output.flush()
            return true
        }

        override fun closeRaw() {
            runCatching { input.close() }
            runCatching { output.close() }
            pfd.close()
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun roleName(r: Role?) = if (r == Role.ACCESSORY) "accessory" else "host"

    private fun deviceKey(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

    private fun label(d: UsbDevice): String =
        (runCatching { d.productName }.getOrNull()?.takeIf { it.isNotBlank() } ?: deviceKey(d))

    private fun remembered(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(PREF_REMEMBERED, emptySet()) ?: emptySet()

    private fun remember(ctx: Context, key: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = (p.getStringSet(PREF_REMEMBERED, emptySet()) ?: emptySet()) + key
        p.edit().putStringSet(PREF_REMEMBERED, set).apply()
    }
}
