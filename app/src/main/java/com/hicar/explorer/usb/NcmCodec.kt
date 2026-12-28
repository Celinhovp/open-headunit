package com.hicar.explorer.usb

/**
 * USB CDC NCM 1.0 NTB16 framing, with Ethernet CRC disabled (NCM0 NDP).
 * Field layouts follow CDC NCM's NTB parameter/NTH16/NDP16 definitions and
 * Linux drivers/net/usb/cdc_ncm.c. Payload remainder applies after ETH_HLEN,
 * as in cdc_ncm's tx_remainder adjustment, rather than to the Ethernet header.
 * Reference: https://android.googlesource.com/kernel/common/+/refs/heads/android-mainline/drivers/net/usb/cdc_ncm.c
 * No Android or API 21 USB dependencies are used here.
 */
internal object NcmCodec {
    private const val NTH16 = 0x484d434e // "NCMH", little endian
    private const val NDP16 = 0x304d434e // "NCM0", no CRC
    private const val ETHERNET_HEADER = 14
    private const val MAX_NTB16 = 65535

    data class Parameters(
        val inMaxSize: Int,
        val outMaxSize: Int,
        val inDivisor: Int = 4,
        val inPayloadRemainder: Int = 0,
        val inAlignment: Int = 4,
        val outDivisor: Int = 4,
        val outPayloadRemainder: Int = 0,
        val outAlignment: Int = 4,
        val outMaxDatagrams: Int = 0,
        val formats: Int = 1
    ) {
        init {
            require(formats and 1 != 0) { "Device does not support NTB16" }
            require(inMaxSize >= 32 && outMaxSize >= 32) { "NTB maximum is too small" }
            require(validAlignment(inDivisor) && validAlignment(outDivisor)) { "Invalid NCM divisor" }
            require(validAlignment(inAlignment) && validAlignment(outAlignment)) { "Invalid NDP alignment" }
            require(inPayloadRemainder in 0 until inDivisor && outPayloadRemainder in 0 until outDivisor) {
                "Invalid NCM payload remainder"
            }
            require(inDivisor <= inMaxSize && inAlignment <= inMaxSize &&
                outDivisor <= outMaxSize && outAlignment <= outMaxSize) { "Alignment exceeds NTB size" }
            require(outMaxDatagrams in 0..65535)
        }

        companion object {
            /** GET_NTB_PARAMETERS response (28 bytes for CDC NCM 1.0). */
            fun parse(bytes: ByteArray): Parameters {
                require(bytes.size >= 28) { "Truncated NTB parameters" }
                require(u16(bytes, 0) in 28..bytes.size) { "Invalid NTB parameter length" }
                return Parameters(
                    inMaxSize = positiveU32(bytes, 4),
                    outMaxSize = positiveU32(bytes, 16),
                    inDivisor = u16(bytes, 8),
                    inPayloadRemainder = u16(bytes, 10),
                    inAlignment = u16(bytes, 12),
                    outDivisor = u16(bytes, 20),
                    outPayloadRemainder = u16(bytes, 22),
                    outAlignment = u16(bytes, 24),
                    outMaxDatagrams = u16(bytes, 26),
                    formats = u16(bytes, 2)
                )
            }
        }
    }

    fun encode(frame: ByteArray, parameters: Parameters, sequence: Int = 0): ByteArray =
        encode(listOf(frame), parameters, sequence)

    /** Host -> device NTB. Out parameters are relative to the USB device. */
    fun encode(frames: List<ByteArray>, parameters: Parameters, sequence: Int = 0): ByteArray {
        require(frames.isNotEmpty() && frames.size <= 16380) { "Invalid datagram count" }
        require(parameters.outMaxDatagrams == 0 || frames.size <= parameters.outMaxDatagrams) {
            "Datagram count exceeds device limit"
        }
        val maximum = minOf(parameters.outMaxSize, MAX_NTB16)
        val ndpOffset = align(12, parameters.outAlignment)
        val ndpLength = 8 + (frames.size + 1) * 4
        require(ndpOffset <= maximum - ndpLength) { "NDP exceeds NTB maximum" }
        val offsets = IntArray(frames.size)
        var end = ndpOffset + ndpLength
        frames.forEachIndexed { index, frame ->
            require(frame.size in ETHERNET_HEADER..MAX_NTB16) { "Invalid Ethernet datagram length" }
            // NCM's payload alignment describes the IP payload, after Ethernet.
            val remainder = (parameters.outPayloadRemainder - ETHERNET_HEADER) and (parameters.outDivisor - 1)
            end += (remainder - end) and (parameters.outDivisor - 1)
            require(end <= maximum - frame.size) { "Datagrams exceed NTB maximum" }
            offsets[index] = end
            end += frame.size
        }
        val ntb = ByteArray(end)
        put32(ntb, 0, NTH16)
        put16(ntb, 4, 12)
        put16(ntb, 6, sequence and 65535)
        put16(ntb, 8, end)
        put16(ntb, 10, ndpOffset)
        put32(ntb, ndpOffset, NDP16)
        put16(ntb, ndpOffset + 4, ndpLength)
        // wNextNdpIndex and final null datagram pair remain zero.
        frames.forEachIndexed { index, frame ->
            put16(ntb, ndpOffset + 8 + index * 4, offsets[index])
            put16(ntb, ndpOffset + 10 + index * 4, frame.size)
            System.arraycopy(frame, 0, ntb, offsets[index], frame.size)
        }
        return ntb
    }

    /**
     * A bulk transfer is not necessarily an entire NTB: both split and combined
     * blocks are accepted. Malformed blocks fail closed and discard pending data;
     * the owner must reset/reopen the USB session rather than forwarding bad IP.
     */
    class Decoder(
        private val maxBlockSize: Int = 16384,
        private val maxDatagramSize: Int = 1514
    ) {
        private var pending = ByteArray(0)

        init {
            require(maxBlockSize in 12..MAX_NTB16)
            require(maxDatagramSize in ETHERNET_HEADER..MAX_NTB16)
        }

        fun reset() { pending = ByteArray(0) }

        fun feed(chunk: ByteArray): List<ByteArray> {
            if (chunk.isEmpty()) return emptyList()
            val result = ArrayList<ByteArray>()
            var chunkOffset = 0
            try {
                // Copy at most one negotiated block at a time, even when callers
                // supply many NTBs in one chunk. Pending memory remains bounded.
                while (chunkOffset < chunk.size) {
                    val count = minOf(maxBlockSize - pending.size, chunk.size - chunkOffset)
                    require(count > 0) { "NTB exceeds negotiated maximum" }
                    pending += chunk.copyOfRange(chunkOffset, chunkOffset + count)
                    chunkOffset += count
                    while (pending.size >= 12) {
                        require(u32(pending, 0) == NTH16 && u16(pending, 4) == 12) { "Invalid NTH16 header" }
                        val length = u16(pending, 8)
                        require(length in 12..maxBlockSize) { "Invalid NTB block length" }
                        if (pending.size < length) break
                        result.addAll(decodeBlock(pending, length))
                        pending = pending.copyOfRange(length, pending.size)
                    }
                }
            } catch (e: IllegalArgumentException) {
                reset()
                throw e
            }
            return result
        }

        private fun decodeBlock(block: ByteArray, length: Int): List<ByteArray> {
            var ndp = u16(block, 10)
            val seen = HashSet<Int>()
            val descriptors = ArrayList<IntRange>()
            descriptors.add(0 until 12)
            val datagrams = ArrayList<IntRange>()
            while (ndp != 0) {
                require(ndp >= 12 && ndp % 4 == 0 && ndp <= length - 16) { "Invalid NDP16 offset" }
                require(seen.add(ndp)) { "Cyclic NDP chain" }
                require(u32(block, ndp) == NDP16) { "Unsupported NDP signature or CRC mode" }
                val ndpLength = u16(block, ndp + 4)
                require(ndpLength >= 16 && ndpLength % 4 == 0 && ndpLength <= length - ndp) { "Invalid NDP16 length" }
                val descriptor = ndp until ndp + ndpLength
                require(descriptors.none { overlaps(it, descriptor) }) { "Overlapping NDPs" }
                descriptors.add(descriptor)
                var terminated = false
                var entry = ndp + 8
                while (entry < ndp + ndpLength) {
                    val offset = u16(block, entry)
                    val size = u16(block, entry + 2)
                    if (offset == 0 && size == 0) { terminated = true; break }
                    require(offset != 0 && size in ETHERNET_HEADER..maxDatagramSize && offset <= length - size) {
                        "Invalid NCM datagram range"
                    }
                    datagrams.add(offset until offset + size)
                    entry += 4
                }
                require(terminated) { "Unterminated NDP16" }
                ndp = u16(block, ndp + 6)
            }
            datagrams.forEachIndexed { index, range ->
                require(descriptors.none { overlaps(it, range) }) { "Datagram overlaps descriptor" }
                require((0 until index).none { overlaps(datagrams[it], range) }) { "Overlapping datagrams" }
            }
            return datagrams.map { block.copyOfRange(it.first, it.last + 1) }
        }
    }

    private fun overlaps(a: IntRange, b: IntRange) = a.first <= b.last && b.first <= a.last
    private fun validAlignment(value: Int) = value >= 4 && value and (value - 1) == 0
    private fun align(value: Int, alignment: Int) = (value + alignment - 1) and (alignment - 1).inv()
    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
    private fun u32(b: ByteArray, o: Int) = u16(b, o) or (u16(b, o + 2) shl 16)
    private fun positiveU32(b: ByteArray, o: Int): Int = u32(b, o).also { require(it > 0) { "NTB size exceeds supported range" } }
    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte() }
    private fun put32(b: ByteArray, o: Int, v: Int) { put16(b, o, v); put16(b, o + 2, v ushr 16) }
}
