package app.remotetv.shared.exec

import app.remotetv.shared.jsonOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FramingTest {
    @Test
    fun roundTripAndHeader() {
        val obj = jsonOf("k" to "req", "id" to "a-1", "seq" to 1, "op" to "hello", "a" to mapOf("proto" to listOf(1)))
        val bytes = Framing.encode(obj)
        val n = Framing.readLength(bytes)
        assertEquals(bytes.size - 4, n)
        assertEquals(0, bytes[0].toInt())
        assertEquals(obj, Framing.decode(bytes.copyOfRange(4, bytes.size)))
    }

    @Test
    fun oversizeRejected() {
        val big = jsonOf("x" to "a".repeat(Framing.MAX_FRAME))
        assertFailsWith<FrameError> { Framing.encode(big) }
        assertFailsWith<FrameError> { Framing.wrap(ByteArray(0)) }
        // exactly at the limit is fine
        Framing.wrap(ByteArray(Framing.MAX_FRAME) { 'a'.code.toByte() })
    }

    @Test
    fun partialReadsByteByByte() {
        val frames = (1..3).map { Framing.encode(jsonOf("k" to "res", "id" to "x-$it", "ok" to true)) }
        val stream = frames.reduce { a, b -> a + b }
        val dec = FrameDecoder()
        val out = mutableListOf<ByteArray>()
        for (b in stream) out += dec.feed(byteArrayOf(b))
        assertEquals(3, out.size)
        assertEquals("x-2", Framing.decode(out[1])["id"].toString().trim('"'))
        assertEquals(0, dec.buffered)
    }

    @Test
    fun manyFramesInOneChunkAndSplitHeader() {
        val a = Framing.encode(jsonOf("n" to 1))
        val b = Framing.encode(jsonOf("n" to 2))
        val dec = FrameDecoder()
        val all = a + b
        assertEquals(1, dec.feed(all, 0, a.size + 2).size)   // b's header split
        assertEquals(1, dec.feed(all, a.size + 2, b.size - 2).size)
    }

    @Test
    fun badLengthAndGarbage() {
        val dec = FrameDecoder()
        assertFailsWith<FrameError> { dec.feed(Framing.header(Framing.MAX_FRAME + 1)) }
        assertFailsWith<FrameError> { FrameDecoder().feed(Framing.header(0)) }
        assertFailsWith<FrameError> { Framing.decode("[1,2]".encodeToByteArray()) }
        assertFailsWith<FrameError> { Framing.decode("{nope".encodeToByteArray()) }
    }

    @Test
    fun deliveryClasses() {
        assertEquals("done", deliveryOf(null))
        assertEquals("not_delivered", deliveryOf("E_USB_DOWN"))
        assertEquals("not_delivered", deliveryOf("E_EXPIRED"))
        assertEquals("ambiguous", deliveryOf("E_CEC_NACK"))
        assertEquals("ambiguous", deliveryOf("E_TIMEOUT"))
    }

    @Test
    fun keymapTyping() {
        assertEquals(2 to "lo", ExecKeymap.typingEdit("helxx", "hello").let { it.first to it.second })
        val batches = ExecKeymap.typingBatches("", "a".repeat(70))
        assertEquals(listOf(64, 6), batches.map { it.size })
        assertEquals(ExecKeymap.SHIFT to 0x04, ExecKeymap.textKeys("A")[0])
        assertTrue(ExecKeymap.unsupportedChars("héllo").contains('é'))
        assertEquals(0x52, ExecKeymap.HID_KEYS.getValue(ExecKeymap.logical("KEY_UP")).usage)
        assertEquals("0xE0E09966", ExecKeymap.irCode("power_on"))
    }
}
