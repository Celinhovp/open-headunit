package com.hicar.explorer.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NcmCodecTest {
    private val parameters = NcmCodec.Parameters(16384, 16384)
    private val ethernet1 = ByteArray(60) { it.toByte() }
    private val ethernet2 = ByteArray(100) { (it + 70).toByte() }

    @Test fun parsesUsbParameterWireLayoutAndRejectsUnsupportedLayouts() {
        val wire = hex("1c00 0300 00400000 0400 0000 0400 0000 00800000 1000 0400 0800 0700")
        val p = NcmCodec.Parameters.parse(wire)
        assertEquals(16384, p.inMaxSize)
        assertEquals(32768, p.outMaxSize)
        assertEquals(4, p.inDivisor)
        assertEquals(4, p.inAlignment)
        assertEquals(16, p.outDivisor)
        assertEquals(4, p.outPayloadRemainder)
        assertEquals(8, p.outAlignment)
        assertEquals(7, p.outMaxDatagrams)
        assertEquals(3, p.formats)
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Parameters.parse(wire.copyOf(27)) }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Parameters.parse(wire.copyOf().apply { this[2] = 2 }) }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Parameters.parse(wire.copyOf().apply { this[20] = 3 }) }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Parameters.parse(wire.copyOf().apply { this[22] = 16 }) }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Parameters.parse(wire.copyOf().apply { this[7] = 0x80.toByte() }) }
    }

    @Test fun alignsIpPayloadAndNdpUsingDeviceOutParameters() {
        val p = parameters.copy(outDivisor = 16, outPayloadRemainder = 4, outAlignment = 16)
        val encoded = NcmCodec.encode(listOf(ethernet1, ethernet2), p, 65535)
        // Independent wire offsets: NDP @16, payloads @38 and @102.
        assertArrayEquals(hex("4e434d48 0c00 ffff ca00 1000 00000000"), encoded.copyOfRange(0, 16))
        assertArrayEquals(hex("4e434d30 1400 0000 2600 3c00 6600 6400 00000000"), encoded.copyOfRange(16, 36))
        assertArrayEquals(ethernet1, encoded.copyOfRange(38, 98))
        assertArrayEquals(ethernet2, encoded.copyOfRange(102, 202))
        assertEquals(4, (38 + 14) % 16)
        assertEquals(4, (102 + 14) % 16)
    }

    @Test fun decodesAnIndependentVectorWithChainedNdps() {
        val block = chainedVector()
        val decoded = NcmCodec.Decoder().feed(block)
        assertEquals(2, decoded.size)
        assertArrayEquals(ByteArray(14) { 0x11 }, decoded[0])
        assertArrayEquals(ByteArray(14) { 0x22 }, decoded[1])
    }

    @Test fun acceptsSplitHeadersSplitPayloadsAndCoalescedBlocks() {
        val decoder = NcmCodec.Decoder()
        val first = NcmCodec.encode(ethernet1, parameters)
        val second = NcmCodec.encode(ethernet2, parameters, 1)
        val bytes = first + second + chainedVector()
        val result = ArrayList<ByteArray>()
        // Force every header/length/descriptor field to cross a bulk boundary.
        bytes.forEach { result.addAll(decoder.feed(byteArrayOf(it))) }
        assertEquals(4, result.size)
        assertArrayEquals(ethernet1, result[0])
        assertArrayEquals(ethernet2, result[1])
        val coalesced = NcmCodec.Decoder().feed(bytes)
        assertEquals(4, coalesced.size)
        result.indices.forEach { assertArrayEquals(result[it], coalesced[it]) }
    }

    @Test fun drainsManyCoalescedNtbsWithoutGrowingPendingToChunkSize() {
        val block = chainedVector()
        val chunk = ByteArray(block.size * 200)
        repeat(200) { System.arraycopy(block, 0, chunk, it * block.size, block.size) }
        assertEquals(400, NcmCodec.Decoder(maxBlockSize = 128).feed(chunk).size)
    }

    @Test fun rejectsMalformedRangesCyclesCrcAndUnterminatedTables() {
        val good = chainedVector()
        listOf(
            good.copyOf().apply { this[4] = 16 }, // Unsupported NTH header length.
            good.copyOf().apply { this[10] = 8 }, // NDP overlaps NTH.
            good.copyOf().apply { this[15] = 0x31 }, // NCM1, CRC enabled.
            good.copyOf().apply { this[16] = 12 }, // NDP smaller than minimum.
            good.copyOf().apply { this[18] = 12 }, // Self-cycle.
            good.copyOf().apply { this[20] = 70 }, // Datagram extends past block end.
            good.copyOf().apply { this[20] = 28 }, // Datagram overlaps chained NDP.
            good.copyOf().apply { this[36] = 44 }, // Two datagrams alias each other.
            good.copyOf().apply { this[24] = 58; this[26] = 14 }, // No null terminator.
            good.copyOf().apply { this[8] = 1 }, // Invalid block length.
            good.copyOf().apply { this[18] = 64 } // Chained NDP header out of bounds.
        ).forEach { malformed ->
            assertThrows(IllegalArgumentException::class.java) { NcmCodec.Decoder().feed(malformed) }
        }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Decoder(maxBlockSize = 64).feed(good) }
    }

    @Test fun malformedBlockDiscardsPartialState() {
        val decoder = NcmCodec.Decoder()
        val bad = chainedVector().apply { this[0] = 0 }
        decoder.feed(bad.copyOfRange(0, 7))
        assertThrows(IllegalArgumentException::class.java) { decoder.feed(bad.copyOfRange(7, bad.size)) }
        assertEquals(2, decoder.feed(chainedVector()).size)
        decoder.feed(chainedVector().copyOfRange(0, 11))
        decoder.reset()
        assertEquals(2, decoder.feed(chainedVector()).size)
    }

    @Test fun encoderHonorsTransferAndDatagramLimits() {
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.encode(ethernet1, parameters.copy(outMaxSize = 64)) }
        assertThrows(IllegalArgumentException::class.java) {
            NcmCodec.encode(listOf(ethernet1, ethernet2), parameters.copy(outMaxDatagrams = 1))
        }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.encode(ByteArray(13), parameters) }
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.encode(emptyList(), parameters) }
        val encoded = NcmCodec.encode(ethernet2, parameters)
        assertThrows(IllegalArgumentException::class.java) { NcmCodec.Decoder(maxDatagramSize = 60).feed(encoded) }
    }

    private fun chainedVector(): ByteArray =
        hex("4e434d48 0c00 2a00 4800 0c00 " +
            "4e434d30 1000 1c00 2c00 0e00 00000000 " +
            "4e434d30 1000 0000 3a00 0e00 00000000") +
            ByteArray(14) { 0x11 } + ByteArray(14) { 0x22 }

    private fun hex(value: String): ByteArray = value.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
