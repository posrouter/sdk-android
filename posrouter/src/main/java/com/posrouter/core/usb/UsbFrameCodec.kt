package com.posrouter.core.usb

import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Wire format of the USB link (both directions):
 *   "PRU1" (4 bytes) | body length (int32 big-endian) | body (UTF-8 JSON)
 * Body kinds:
 *   {"t":"hello","role":"host|accessory","ns":"lensing.SUPY.MID._.TID","v":1}
 *   {"t":"ping"}
 *   {"t":"msg","s":subject,"r":replyTo?,"d":payload}   (payload = the exact NATS payload string)
 *   topen/topened/tfail/tdata/tclose                    (TCP relay, see UsbTunnel)
 *
 * A single 0x00 pad byte may follow a frame: USB bulk reads only return on a short packet, so a write
 * whose total length is an exact multiple of the max packet size (512) gets one pad byte instead of
 * relying on a zero-length packet. The decoder skips 0x00 between frames.
 */
internal object UsbFrameCodec {
    private val MAGIC = byteArrayOf('P'.code.toByte(), 'R'.code.toByte(), 'U'.code.toByte(), '1'.code.toByte())
    private const val HEADER = 8
    const val MAX_BODY = 1 shl 20
    private const val PACKET = 512

    fun encode(body: JSONObject): ByteArray {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BODY) { "USB frame too large: ${bytes.size}" }
        val out = ByteArrayOutputStream(HEADER + bytes.size + 1)
        out.write(MAGIC)
        val n = bytes.size
        out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        out.write(bytes)
        if (out.size() % PACKET == 0) out.write(0)
        return out.toByteArray()
    }

    fun msg(subject: String, replyTo: String?, payload: String): ByteArray =
        encode(JSONObject().put("t", "msg").put("s", subject).apply { if (!replyTo.isNullOrBlank()) put("r", replyTo) }.put("d", payload))

    fun hello(role: String, namespace: String?, tunnel: Boolean = false): ByteArray =
        encode(JSONObject().put("t", "hello").put("role", role).put("ns", namespace ?: "").put("tunnel", tunnel).put("v", 1))

    fun ping(): ByteArray = encode(JSONObject().put("t", "ping"))

    /** Streaming decoder: feed raw bulk reads, get complete frame bodies back. Not thread-safe (one reader). */
    class Decoder {
        private var buf = ByteArray(32 * 1024)
        private var len = 0

        fun feed(data: ByteArray, n: Int, onFrame: (JSONObject) -> Unit) {
            if (n <= 0) return
            ensure(len + n)
            System.arraycopy(data, 0, buf, len, n)
            len += n
            var pos = 0
            while (true) {
                while (pos < len && buf[pos] == 0.toByte()) pos++
                if (len - pos < HEADER) break
                if (!(buf[pos] == MAGIC[0] && buf[pos + 1] == MAGIC[1] && buf[pos + 2] == MAGIC[2] && buf[pos + 3] == MAGIC[3])) {
                    pos++ // resync
                    continue
                }
                val bodyLen = ((buf[pos + 4].toInt() and 0xff) shl 24) or ((buf[pos + 5].toInt() and 0xff) shl 16) or
                    ((buf[pos + 6].toInt() and 0xff) shl 8) or (buf[pos + 7].toInt() and 0xff)
                if (bodyLen < 0 || bodyLen > MAX_BODY) { pos++; continue }
                if (len - pos < HEADER + bodyLen) break
                val body = String(buf, pos + HEADER, bodyLen, Charsets.UTF_8)
                pos += HEADER + bodyLen
                runCatching { JSONObject(body) }.getOrNull()?.let(onFrame)
            }
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, len - pos)
                len -= pos
            }
        }

        fun reset() { len = 0 }

        private fun ensure(cap: Int) {
            if (cap <= buf.size) return
            var n = buf.size
            while (n < cap) n *= 2
            buf = buf.copyOf(n)
        }
    }
}
