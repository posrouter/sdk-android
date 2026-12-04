package com.posrouter.core.usb

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Borrow the terminal's internet over the USB link (1.6.21).
 *
 * POS side (USB host): a local HTTP CONNECT proxy on 127.0.0.1. Each CONNECT becomes a tunnel stream over
 * the link; bytes are relayed untouched, so TLS stays end-to-end between the POS app and its server — the
 * terminal never sees plaintext or credentials.
 * Terminal side (accessory): opens the outbound TCP connection with its own network, but only to hosts in
 * [allowedHosts] on port 443. Empty allow-list = tunnel refused (default).
 *
 * Frames (JSON on the link): topen{id,host,port} → topened{id} | tfail{id,err}; tdata{id,b=base64}; tclose{id}.
 */
internal object UsbTunnel {
    private const val TAG = "POSRouter.UsbTunnel"
    private const val OPEN_TIMEOUT_S = 15L
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_CHUNK = 16 * 1024
    private const val MAX_HEADER = 8 * 1024
    private val EOF = ByteArray(0)

    /** Terminal side: hosts the POS may reach through us (port 443 only). */
    @Volatile var allowedHosts: Set<String> = emptySet()

    val acceptsTunnels: Boolean get() = allowedHosts.isNotEmpty()

    private val streams = ConcurrentHashMap<Int, Stream>()
    private val pendingOpens = ConcurrentHashMap<Int, CompletableFuture<String?>>()
    private val nextId = AtomicInteger(1)
    private var server: ServerSocket? = null
    private val serverLock = Any()

    // ------------------------------------------------------------ POS side: local CONNECT proxy

    /** Starts (once) the loopback proxy and returns its port. */
    fun ensureProxy(): Int? = synchronized(serverLock) {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        return try {
            val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            server = s
            thread(name = "posrouter-usb-proxy", isDaemon = true) {
                while (!s.isClosed) {
                    val client = try { s.accept() } catch (_: Exception) { break }
                    thread(name = "posrouter-usb-proxy-conn", isDaemon = true) { handleProxyClient(client) }
                }
            }
            Log.i(TAG, "USB tunnel proxy listening on 127.0.0.1:${s.localPort}")
            s.localPort
        } catch (e: Exception) {
            Log.w(TAG, "proxy start failed", e)
            null
        }
    }

    private fun handleProxyClient(client: Socket) {
        try {
            client.soTimeout = 10_000
            val header = readHeader(client) ?: return reply(client, "400 Bad Request")
            val first = header.lineSequence().firstOrNull()?.trim().orEmpty()
            val parts = first.split(' ')
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) {
                return reply(client, "405 Method Not Allowed")
            }
            val host = parts[1].substringBeforeLast(':')
            val port = parts[1].substringAfterLast(':', "443").toIntOrNull() ?: 443
            if (!UsbLink.peerAcceptsTunnel()) return reply(client, "502 USB terminal link not available")

            val id = nextId.getAndIncrement()
            val opened = CompletableFuture<String?>()
            pendingOpens[id] = opened
            if (!UsbLink.sendFrame(JSONObject().put("t", "topen").put("id", id).put("host", host).put("port", port))) {
                pendingOpens.remove(id)
                return reply(client, "502 USB terminal link dropped")
            }
            val err = try {
                opened.get(OPEN_TIMEOUT_S, TimeUnit.SECONDS)
            } catch (_: Exception) {
                "timeout"
            } finally {
                pendingOpens.remove(id)
            }
            if (err != null) {
                UsbLink.sendFrame(JSONObject().put("t", "tclose").put("id", id))
                return reply(client, "502 $err")
            }
            client.getOutputStream().apply {
                write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            client.soTimeout = 0
            Stream(id, client).also { streams[id] = it }.start()
        } catch (e: Exception) {
            Log.w(TAG, "proxy client failed", e)
            runCatching { client.close() }
        }
    }

    private fun readHeader(client: Socket): String? {
        val input = client.getInputStream()
        val out = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (out.size() < MAX_HEADER) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b == 13) 1 else 0
            if (matched == 4) return out.toString("ISO-8859-1")
        }
        return null
    }

    private fun reply(client: Socket, status: String) {
        runCatching {
            client.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            client.getOutputStream().flush()
        }
        runCatching { client.close() }
    }

    // ------------------------------------------------------------ frames from the link

    fun onFrame(type: String, f: JSONObject) {
        val id = f.optInt("id", -1)
        if (id < 0) return
        when (type) {
            "topen" -> onOpenRequest(id, f.optString("host"), f.optInt("port", 443))
            "topened" -> pendingOpens[id]?.complete(null)
            "tfail" -> pendingOpens[id]?.complete(f.optString("err").ifBlank { "refused" })
            "tdata" -> {
                val bytes = runCatching { Base64.decode(f.optString("b"), Base64.NO_WRAP) }.getOrNull() ?: return
                streams[id]?.enqueue(bytes)
            }
            "tclose" -> streams[id]?.closeFromPeer()
        }
    }

    /** Terminal side: dial out with this device's network, allow-listed hosts only. */
    private fun onOpenRequest(id: Int, host: String, port: Int) {
        val allowed = host.isNotBlank() && port == 443 && allowedHosts.any { it.equals(host, ignoreCase = true) }
        if (!allowed) {
            Log.w(TAG, "tunnel to $host:$port refused (not allow-listed)")
            UsbLink.sendFrame(JSONObject().put("t", "tfail").put("id", id).put("err", "host not allowed"))
            return
        }
        thread(name = "posrouter-usb-dial", isDaemon = true) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.tcpNoDelay = true
                val s = Stream(id, socket)
                streams[id] = s
                if (!UsbLink.sendFrame(JSONObject().put("t", "topened").put("id", id))) {
                    s.close()
                    return@thread
                }
                s.start()
            } catch (e: Exception) {
                runCatching { socket.close() }
                Log.w(TAG, "tunnel dial $host failed: ${e.message}")
                UsbLink.sendFrame(JSONObject().put("t", "tfail").put("id", id).put("err", "terminal could not reach $host"))
            }
        }
    }

    /** Link went down: every stream rides on it, so all of them end now. */
    fun onLinkDown() {
        pendingOpens.values.forEach { it.complete("USB link down") }
        pendingOpens.clear()
        streams.values.toList().forEach { it.close() }
        streams.clear()
    }

    // ------------------------------------------------------------ one relayed TCP stream

    private class Stream(val id: Int, private val socket: Socket) {
        private val outQ = LinkedBlockingQueue<ByteArray>()
        @Volatile private var closed = false
        @Volatile private var peerClosed = false

        fun start() {
            thread(name = "posrouter-usb-t$id-w", isDaemon = true) {
                try {
                    val out = socket.getOutputStream()
                    while (true) {
                        val b = outQ.take()
                        if (b === EOF) break
                        out.write(b)
                        out.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    close()
                }
            }
            thread(name = "posrouter-usb-t$id-r", isDaemon = true) {
                val buf = ByteArray(READ_CHUNK)
                try {
                    val input = socket.getInputStream()
                    while (!closed) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                        if (!UsbLink.sendFrame(JSONObject().put("t", "tdata").put("id", id).put("b", b64))) break
                    }
                } catch (_: Exception) {
                } finally {
                    if (!peerClosed) UsbLink.sendFrame(JSONObject().put("t", "tclose").put("id", id))
                    close()
                }
            }
        }

        fun enqueue(bytes: ByteArray) {
            if (!closed && bytes.isNotEmpty()) outQ.offer(bytes)
        }

        /** Peer finished: flush what we have, then close. */
        fun closeFromPeer() {
            peerClosed = true
            outQ.offer(EOF)
        }

        fun close() {
            if (closed) return
            closed = true
            outQ.offer(EOF)
            runCatching { socket.close() }
            streams.remove(id)
        }
    }
}
