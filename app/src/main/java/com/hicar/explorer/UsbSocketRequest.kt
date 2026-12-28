package com.hicar.explorer

import java.io.ByteArrayOutputStream
import java.io.IOException

/** ResourceManager module 4 socket identity, using Huawei terminal-high-bit varints. */
internal data class UsbSocketRequest(val businessId: Int, val tag: ByteArray, val protocolMask: Int) {
    fun response(port: Int): ByteArray {
        require(port in 1..65535) { "Invalid TCP listener port" }
        require(protocolMask and 1 != 0) { "USB request does not offer TCP" }
        val value = encode(0) + encode(port) + encode(6) + encode(businessId) +
            encode(tag.size) + tag + encode(1)
        return encode(4) + encode(value.size) + value
    }

    companion object {
        @Throws(IOException::class)
        fun parse(value: ByteArray): UsbSocketRequest {
            var offset = 0
            fun read(): Int {
                var number = 0L
                for (index in 0..4) {
                    if (offset >= value.size) throw IOException("Truncated USB socket request")
                    val byte = value[offset++].toInt() and 255
                    number = number or ((byte and 127).toLong() shl (index * 7))
                    if (number > Int.MAX_VALUE) throw IOException("USB socket varint overflow")
                    if (byte and 128 != 0) return number.toInt()
                }
                throw IOException("Unterminated USB socket varint")
            }
            if (read() != 6) throw IOException("USB socket channel must be 6")
            val businessId = read()
            val size = read()
            if (size > 4096 || size > value.size - offset) throw IOException("Invalid USB socket tag length")
            val tag = value.copyOfRange(offset, offset + size)
            offset += size
            val mask = read()
            if (mask and 1 == 0) throw IOException("USB socket request does not offer TCP")
            if (offset != value.size) throw IOException("USB socket extensions are not supported")
            return UsbSocketRequest(businessId, tag, mask)
        }

        private fun encode(value: Int): ByteArray {
            require(value >= 0)
            var remaining = value
            val out = ByteArrayOutputStream()
            do {
                val low = remaining and 127
                remaining = remaining ushr 7
                out.write(if (remaining == 0) low or 128 else low)
            } while (remaining != 0)
            return out.toByteArray()
        }
    }
}
