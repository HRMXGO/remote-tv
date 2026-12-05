package app.remotetv.shared.exec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class FrameError(message: String) : Exception(message)

/** Plan 8.4 framing: 4-byte big-endian length + UTF-8 JSON object, at most 16 KiB. */
object Framing {
    const val MAX_FRAME = 16 * 1024
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun header(n: Int): ByteArray = byteArrayOf(
        (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())

    fun readLength(b: ByteArray, off: Int = 0): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    /** JSON body for one frame (no header). Throws FrameError above 16 KiB. */
    fun body(obj: JsonObject): ByteArray {
        val b = obj.toString().encodeToByteArray()
        if (b.size > MAX_FRAME) throw FrameError("frame too large (${b.size} bytes)")
        return b
    }

    /** Header + body. */
    fun encode(obj: JsonObject): ByteArray = wrap(body(obj))

    fun wrap(payload: ByteArray): ByteArray {
        if (payload.isEmpty() || payload.size > MAX_FRAME) throw FrameError("bad frame length ${payload.size}")
        return header(payload.size) + payload
    }

    /** Parse one payload into a JSON object. Throws FrameError on garbage. */
    fun decode(payload: ByteArray): JsonObject {
        val el = try {
            json.parseToJsonElement(payload.decodeToString(throwOnInvalidSequence = true))
        } catch (e: Exception) {
            throw FrameError("bad json: ${e.message}")
        }
        return el as? JsonObject ?: throw FrameError("frame is not an object")
    }
}

/** Incremental decoder for stream transports: feed any chunking, get whole payloads. */
class FrameDecoder {
    private var buf = ByteArray(4096)
    private var len = 0

    /** Returns complete payloads; throws FrameError on a bad length (connection must be dropped). */
    fun feed(data: ByteArray, off: Int = 0, n: Int = data.size - off): List<ByteArray> {
        if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
        data.copyInto(buf, len, off, off + n)
        len += n
        val out = mutableListOf<ByteArray>()
        var pos = 0
        while (len - pos >= 4) {
            val size = Framing.readLength(buf, pos)
            if (size <= 0 || size > Framing.MAX_FRAME) throw FrameError("bad frame length $size")
            if (len - pos - 4 < size) break
            out += buf.copyOfRange(pos + 4, pos + 4 + size)
            pos += 4 + size
        }
        if (pos > 0) {
            buf.copyInto(buf, 0, pos, len)
            len -= pos
        }
        return out
    }

    val buffered: Int get() = len
}
