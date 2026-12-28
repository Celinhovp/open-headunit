package com.hicar.explorer

import org.junit.Assert.*
import org.junit.Test

class ClassicTrustPairProtocolTest {
    private val captured = byteArrayOf(0x5a, 0x00, 0x05, 0x00, 0x2b, 0x09, 0x01, 0x00, 0x9d.toByte(), 0xe8.toByte())

    @Test fun capturedCapabilityQueryIsRecognizedAtEveryReadBoundary() {
        for (split in 0..captured.size) {
            val reader = ClassicTrustPairProtocol()
            val frames = reader.feed(captured.copyOfRange(0, split)) + reader.feed(captured.copyOfRange(split, captured.size))
            assertEquals(1, frames.size)
            assertEquals(0, frames.single().flags)
            assertNull(frames.single().sequence)
            assertEquals(0x2b09, frames.single().command)
            assertTrue(frames.single().isEmptyCapabilityQuery)
            assertEquals(0, reader.rejectedFrames)
        }
    }

    @Test fun coalescedReadsAndSingleByteReadsPreserveFrames() {
        assertEquals(2, ClassicTrustPairProtocol().feed(captured + captured).size)
        val reader = ClassicTrustPairProtocol()
        assertEquals(1, captured.flatMap { reader.feed(byteArrayOf(it)) }.size)
    }

    @Test fun corruptCrcAndOversizedLengthAreRejectedAndNextFrameRecovered() {
        val corrupt = captured.copyOf().also { it[8] = 0 }
        val reader = ClassicTrustPairProtocol(maxBodySize = 64)
        val frames = reader.feed(byteArrayOf(0x55, 0x5a, 0x7f, 0x7f) + corrupt + captured)
        assertEquals(1, frames.size)
        assertTrue(frames.single().isEmptyCapabilityQuery)
        assertEquals(2, reader.rejectedFrames)
    }

    @Test fun fragmentedTransportIsNotMisclassifiedAsServiceCommand() {
        // Synthetic transport fixture with CRC independently computed using Python crc_hqx.
        val bytes = byteArrayOf(0x5a, 0, 6, 1, 7, 0x2b, 9, 1, 0, 0xe4.toByte(), 0x1f)
        val frame = ClassicTrustPairProtocol().feed(bytes).single()
        assertEquals(7, frame.sequence)
        assertNull(frame.command)
        assertFalse(frame.isEmptyCapabilityQuery)
    }
}
