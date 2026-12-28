package com.hicar.explorer

import java.io.InputStream

/**
 * Splits a USB Nearby TCP stream into logical HiCar messages.
 *
 * The stream may deliver:
 *  - Huawei 0x7F-framed CCMP/Module packets (magic + varint TLV header + payload + CRC16),
 *  - Google Nearby 4-byte big-endian length-prefixed frames,
 *  - plain unframed text/JSON messages (RTSP/DMSDP) sent as a single write.
 *
 * TCP fragmentation and coalescing are handled by buffering across reads.
 */
class NearbyStreamReader {
    private var buffer = ByteArray(0)
    private var offset = 0

    fun read(input: InputStream): ByteArray? {
        var eof = false
        while (true) {
            val available = buffer.size - offset
            if (available > 0) {
                val frame = extractFrame(buffer, offset, buffer.size, eof)
                if (frame != null) {
                    offset += frame.first
                    compact()
                    return frame.second
                }
            }
            if (eof) {
                if (available > 0) {
                    val rest = buffer.copyOfRange(offset, buffer.size)
                    offset = buffer.size
                    compact()
                    return rest
                }
                return null
            }
            val temp = ByteArray(8192)
            val count = input.read(temp)
            if (count < 0) {
                eof = true
                continue
            }
            if (count == 0) continue
            append(temp, count)
        }
    }

    private fun append(data: ByteArray, count: Int) {
        if (offset > 0) compact()
        val out = ByteArray(buffer.size + count)
        buffer.copyInto(out)
        data.copyInto(out, buffer.size, 0, count)
        buffer = out
    }

    private fun compact() {
        if (offset == 0) return
        val rest = buffer.size - offset
        if (rest == 0) {
            buffer = ByteArray(0)
        } else {
            val out = ByteArray(rest)
            buffer.copyInto(out, 0, offset, buffer.size)
            buffer = out
        }
        offset = 0
    }

    /** Returns Pair(bytes consumed, message payload), or null if more input is needed. */
    private fun extractFrame(data: ByteArray, start: Int, limit: Int, eof: Boolean): Pair<Int, ByteArray>? {
        if (data[start] == 0x7F.toByte()) {
            when (val len = ccmpFrameLength(data, start, limit)) {
                -1 -> return null // incomplete header
                -2 -> { // unparseable magic frame: flush up to the next magic byte
                    var end = start + 1
                    while (end < limit && data[end] != 0x7F.toByte()) end++
                    return (end - start) to data.copyOfRange(start, end)
                }
                else -> if (len > 0 && start + len <= limit) {
                    return len to data.copyOfRange(start, start + len)
                } else return null
            }
        }
        // Google Nearby 4-byte big-endian length prefix.
        if (limit - start >= 4) {
            val length = ((data[start].toInt() and 0xFF) shl 24) or
                ((data[start + 1].toInt() and 0xFF) shl 16) or
                ((data[start + 2].toInt() and 0xFF) shl 8) or
                (data[start + 3].toInt() and 0xFF)
            if (length in 1..MAX_FRAME && start + 4 + length <= limit) {
                return (4 + length) to data.copyOfRange(start + 4, start + 4 + length)
            }
        }
        // Unframed write: deliver the contiguous chunk as one message, but wait for more
        // bytes if we are mid-stream and only the first byte of a possible 0x7F frame arrived.
        if (eof || limit - start >= 2 || data[start] != 0x7F.toByte()) {
            return (limit - start) to data.copyOfRange(start, limit)
        }
        return null
    }

    /**
     * Huawei varint (little-endian 7-bit groups, MSB marks the final byte) plus the
     * CCMP header: magic, module, encrypt TLV, payload length, payload, CRC16.
     * Returns total frame length, -1 if more bytes are needed, -2 if malformed.
     */
    private fun ccmpFrameLength(data: ByteArray, start: Int, limit: Int): Int {
        var p = start + 1
        fun varint(): Int {
            var value = 0
            var shift = 0
            while (shift < 35) {
                if (p >= limit) return -1
                val b = data[p++].toInt() and 0xFF
                value = value or ((b and 0x7F) shl shift)
                if ((b and 0x80) != 0) return value
                shift += 7
            }
            return -2
        }
        val module = varint()
        if (module == -2) return -2
        if (module < 0) return -1
        val encTag = varint()
        if (encTag == -2) return -2
        if (encTag < 0) return -1
        val encLen = varint()
        if (encLen == -2) return -2
        if (encLen < 0) return -1
        if (encLen > MAX_FRAME) return -2
        p += encLen
        if (p >= limit) return -1
        val payloadLen = varint()
        if (payloadLen == -2) return -2
        if (payloadLen < 0) return -1
        if (payloadLen > MAX_FRAME) return -2
        val total = (p - start) + payloadLen + 2 // CRC16
        return if (total <= MAX_FRAME + 64) total else -2
    }

    private companion object {
        const val MAX_FRAME = 1 shl 20
    }
}
