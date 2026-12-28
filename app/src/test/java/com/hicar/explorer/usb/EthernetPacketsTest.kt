package com.hicar.explorer.usb

import org.junit.Assert.*
import org.junit.Test

class EthernetPacketsTest {
    // Independent Ethernet-free IPv4/UDP capture fixture: 192.0.2.1:1234 ->
    // 198.51.100.2:5678, payload "abc", UDP checksum deliberately disabled.
    private fun fixture() = hex("4500001f1234000040117c63c0000201c633640204d2162e000b0000616263")

    @Test fun acceptsIndependentIpv4FixtureAndRejectsInvalidLengthsAndChecksums() {
        val packet = fixture()
        val parsed = requireNotNull(EthernetPackets.parseUdp(packet))
        assertEquals(1234, parsed.sourcePort)
        assertEquals(5678, parsed.destinationPort)
        assertArrayEquals("abc".toByteArray(), parsed.body)
        listOf(
            packet.copyOf(30), packet.copyOf().apply { this[10] = 0 },
            packet.copyOf().apply { this[24] = 0; this[25] = 10 },
            packet.copyOf().apply { this[26] = 1 },
            fixIpChecksum(packet.copyOf().apply { this[6] = 0x20 }),
            fixIpChecksum(packet.copyOf().apply { this[6] = 0x80.toByte() }),
            fixIpChecksum(packet.copyOf().apply { this[8] = 0 })
        ).forEach { assertNull(EthernetPackets.parseUdp(it)) }
        // Ethernet trailing padding is outside the IPv4 total length.
        assertNotNull(EthernetPackets.parseUdp(packet + ByteArray(17)))
    }

    @Test fun emittedOddLengthUdpHasIndependentPseudoHeaderChecksum() {
        val source = byteArrayOf(192.toByte(), 0, 2, 1)
        val dest = byteArrayOf(198.toByte(), 51, 100, 2)
        val packet = EthernetPackets.udp(source, dest, 1234, 5678, "abc".toByteArray())
        assertEquals(0x343e, EthernetPackets.u16(packet, 26))
        assertNotNull(EthernetPackets.parseUdp(packet))
        packet[30] = 0
        assertNull(EthernetPackets.parseUdp(packet))
    }

    @Test fun checksRfc1071ChecksumAndRejectsMalformedAddresses() {
        assertEquals(0x220d, EthernetPackets.checksum(hex("0001f203f4f5f6f7")))
        listOf("1.2.3", "1.2.3.256", "+1.2.3.4", "1.2.3.-1").forEach {
            assertThrows(IllegalArgumentException::class.java) { EthernetPackets.ip(it) }
        }
    }

    private fun fixIpChecksum(p: ByteArray): ByteArray {
        p[10] = 0; p[11] = 0
        EthernetPackets.put16(p, 10, EthernetPackets.checksum(p, 0, 20))
        return p
    }
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
