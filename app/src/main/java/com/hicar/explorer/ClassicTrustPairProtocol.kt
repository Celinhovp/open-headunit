package com.hicar.explorer

/**
 * Bounded reader for the iConnect FD9A transport, not the HiCar 0x7F protocol.
 * Wire layout is backed by iConnect r.c$a.a/b and r.c.b (see the analysis document).
 * It deliberately implements no trust-token exchange or success response.
 */
internal class ClassicTrustPairProtocol(private val maxBodySize: Int = 8192) {
    init { require(maxBodySize in 2..65535) }

    data class Frame(val flags: Int, val sequence: Int?, val payload: ByteArray) {
        // A fragmented transport body is not a complete service command.
        val command: Int?
            get() = if (flags and 3 == 0 && payload.size >= 2) {
                ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff)
            } else null

        val commandName: String
            get() = when (command) {
                0x2b09 -> "TrustPair capability query"
                0x2b0a -> "TrustPair device information query"
                0x2b0b -> "TrustPair token query"
                0x2b0c -> "TrustPair random query"
                0x2b0d -> "TrustPair token verification"
                else -> "Unclassified TrustPair transport"
            }

        val isEmptyCapabilityQuery: Boolean
            get() = command == 0x2b09 && payload.contentEquals(byteArrayOf(0x2b, 0x09, 0x01, 0x00))
    }

    private val pending = ByteArray(maxBodySize + 5)
    private var pendingSize = 0
    var rejectedFrames: Int = 0
        private set

    /** Handles RFCOMM reads split or combined at arbitrary byte boundaries. */
    fun feed(bytes: ByteArray): List<Frame> {
        val frames = ArrayList<Frame>()
        // Append one byte at a time to retain an absolute bound even for a large caller input.
        for (byte in bytes) {
            if (pendingSize == 0 && byte != 0x5a.toByte()) continue
            pending[pendingSize++] = byte
            while (pendingSize >= 3) {
                val bodySize = ((pending[1].toInt() and 0xff) shl 8) or (pending[2].toInt() and 0xff)
                if (bodySize !in 1..maxBodySize) {
                    rejectAndResync()
                    continue
                }
                val total = bodySize + 5
                if (pendingSize < total) break
                val expected = ((pending[total - 2].toInt() and 0xff) shl 8) or
                    (pending[total - 1].toInt() and 0xff)
                val flags = pending[3].toInt() and 0xff
                val hasSequence = flags and 3 != 0
                if (crc16(pending, total - 2) != expected || (hasSequence && bodySize < 2)) {
                    rejectAndResync()
                    continue
                }
                frames += Frame(flags, if (hasSequence) pending[4].toInt() and 0xff else null,
                    pending.copyOfRange(if (hasSequence) 5 else 4, total - 2))
                removePrefix(total)
                discardNoise()
            }
        }
        return frames
    }

    private fun rejectAndResync() {
        rejectedFrames++
        removePrefix(1)
        discardNoise()
    }

    private fun discardNoise() {
        val next = (0 until pendingSize).firstOrNull { pending[it] == 0x5a.toByte() }
        if (next == null) pendingSize = 0 else removePrefix(next)
    }

    private fun removePrefix(count: Int) {
        System.arraycopy(pending, count, pending, 0, pendingSize - count)
        pendingSize -= count
    }

    private fun crc16(bytes: ByteArray, count: Int): Int {
        var crc = 0
        for (i in 0 until count) {
            crc = crc xor ((bytes[i].toInt() and 0xff) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xffff
        }
        return crc
    }
}
