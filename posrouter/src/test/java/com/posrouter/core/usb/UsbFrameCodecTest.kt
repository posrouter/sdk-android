package com.posrouter.core.usb

import com.posrouter.core.lensing.LensingSubjects
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbFrameCodecTest {
    private fun decodeAll(chunks: List<ByteArray>): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val d = UsbFrameCodec.Decoder()
        chunks.forEach { d.feed(it, it.size) { f -> out += f } }
        return out
    }

    @Test
    fun roundTripMsgWithReplyTo() {
        val f = decodeAll(listOf(UsbFrameCodec.msg("lensing.SUPY.M1._.TID001.query", "_INBOX.x", "{\"a\":1}"))).single()
        assertEquals("msg", f.getString("t"))
        assertEquals("lensing.SUPY.M1._.TID001.query", f.getString("s"))
        assertEquals("_INBOX.x", f.getString("r"))
        assertEquals("{\"a\":1}", f.getString("d"))
    }

    @Test
    fun framesSplitAcrossReadsAndConcatenated() {
        val a = UsbFrameCodec.hello("host", "lensing.SUPY.M1._.TID001")
        val b = UsbFrameCodec.msg("s.pay", null, "x".repeat(40_000))
        val c = UsbFrameCodec.ping()
        val all = a + b + c
        val chunks = all.toList().chunked(777).map { it.toByteArray() }
        val frames = decodeAll(chunks)
        assertEquals(listOf("hello", "msg", "ping"), frames.map { it.getString("t") })
        assertEquals(40_000, frames[1].getString("d").length)
    }

    @Test
    fun writesThatAreMultipleOf512GetPadByteAndStillDecode() {
        // find a payload length that makes the frame exactly 512 before padding
        var payload = ""
        var bytes: ByteArray
        var n = 0
        while (true) {
            payload = "y".repeat(n)
            val body = JSONObject().put("t", "msg").put("s", "a.b").put("d", payload).toString().toByteArray()
            if ((8 + body.size) % 512 == 0) break
            n++
        }
        bytes = UsbFrameCodec.msg("a.b", null, payload)
        assertTrue(bytes.size % 512 != 0)
        assertEquals(0.toByte(), bytes.last())
        val frames = decodeAll(listOf(bytes, UsbFrameCodec.ping()))
        assertEquals(2, frames.size)
        assertEquals(payload, frames[0].getString("d"))
    }

    @Test
    fun garbageBeforeFrameIsSkipped() {
        val junk = byteArrayOf(1, 2, 3, 'P'.code.toByte(), 9)
        val frames = decodeAll(listOf(junk + UsbFrameCodec.ping()))
        assertEquals(1, frames.size)
    }

    @Test
    fun subjectMatching() {
        assertTrue(LensingSubjects.matches("lensing.SUPY.M1._.TID001.pay", "lensing.SUPY.M1._.TID001.pay"))
        assertTrue(LensingSubjects.matches("lensing.SUPY.M1.*._ALL.query", "lensing.SUPY.M1._._ALL.query"))
        assertFalse(LensingSubjects.matches("lensing.SUPY.M1.*._ALL.query", "lensing.SUPY.M1._.TID001.query"))
        assertTrue(LensingSubjects.matches("lensing.SUPY.M1._.TID001.>", "lensing.SUPY.M1._.TID001.result"))
        assertFalse(LensingSubjects.matches("lensing.SUPY.M1._.TID001.>", "lensing.SUPY.M1._.TID001"))
        assertFalse(LensingSubjects.matches("lensing.SUPY.M1._.TID001.pay", "lensing.SUPY.M1._.TID002.pay"))
    }
}
