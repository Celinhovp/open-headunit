package com.hicar.explorer.usb

import org.junit.Assert.*
import org.junit.Test

class UsbEthernetLinkTest {
    private val hostMac = hex("020304050607")
    private val peerMac = hex("0208090a0b0c")
    private val hostIp = hex("c0a84202")
    private val peerIp = hex("c0a84201")
    private val broadcast = ByteArray(6) { -1 }

    private class Harness(val hostMac: ByteArray, ready: Boolean = true) {
        val sent = ArrayList<ByteArray>()
        val leased = ArrayList<DhcpClient.Lease>()
        val incoming = ArrayList<ByteArray>()
        val failures = ArrayList<String>()
        var endpointReady = ready
        val link = UsbEthernetLink(hostMac, { sent.add(it) }, { leased.add(it) }, { incoming.add(it) }, { failures.add(it) }, { endpointReady })
        fun lastDhcpXid() = sent.last { it.size > 300 }.copyOfRange(46, 50)
    }

    @Test fun bootsFromIndependentDhcpFramesThenDrainsArpQueueAndPassesIp() {
        val h = bound()
        assertEquals(1, h.leased.size)
        val outgoingIp = udp(hostIp, peerIp, 8899, 40000, "hello phone".toByteArray())
        val sentBefore = h.sent.size
        h.link.transmitIp(outgoingIp)
        assertEquals(sentBefore, h.sent.size)
        h.link.tick(11000)
        assertTrue(h.sent.any { word(it, 12) == 0x0806 })
        h.link.receive(arpReply(), 11001)
        val outgoing = h.sent.last()
        assertArrayEquals(peerMac, outgoing.copyOfRange(0, 6))
        assertArrayEquals(outgoingIp, outgoing.copyOfRange(14, 14 + outgoingIp.size))
        val incoming = udp(peerIp, hostIp, 40000, 8899, "hello car".toByteArray())
        h.link.receive(ethernet(peerMac, hostMac, 0x0800, incoming), 11002)
        assertArrayEquals(incoming, h.incoming.single())
        assertTrue(h.failures.isEmpty())
    }

    @Test fun announcesAndAnswersNearbyDiscoveryOnTheUsbSegment() {
        val h = bound()
        h.link.tick(11000)
        val multicast = h.sent.mapNotNull { EthernetPackets.parseUdp(it.copyOfRange(14, it.size)) }.filter { it.sourcePort == 5353 }
        assertEquals(1, multicast.size)
        assertArrayEquals(hex("e00000fb"), multicast.single().destination)
        assertTrue(String(multicast.single().body, Charsets.ISO_8859_1).contains("ncm.ip=192.168.66.2"))
        val query = hex("000000000001000000000000075f6e6561726279045f746370056c6f63616c00000c8001")
        val before = h.sent.size
        h.link.receive(ethernet(peerMac, hex("01005e0000fb"), 0x0800,
            udp(peerIp, hex("e00000fb"), 5353, 5353, query, 255)), 11100)
        assertEquals(before + 1, h.sent.size)
        val answerFrame = h.sent.last()
        assertArrayEquals(peerMac, answerFrame.copyOfRange(0, 6))
        val answer = requireNotNull(EthernetPackets.parseUdp(answerFrame.copyOfRange(14, answerFrame.size)))
        assertArrayEquals(peerIp, answer.destination)
        assertEquals(0x8400, word(answer.body, 2))
        assertEquals(5, word(answer.body, 6))
        assertEquals(255, answerFrame[22].toInt() and 255)
    }

    @Test fun restrictsTunForwardingToItsLeasePeerAndStopsOnClose() {
        val h = bound()
        val foreign = udp(hex("c0a84209"), hostIp, 40000, 8899, byteArrayOf(1))
        h.link.receive(ethernet(peerMac, hostMac, 0x0800, foreign), 11000)
        assertTrue(h.incoming.isEmpty())
        val before = h.sent.size
        h.link.transmitIp(udp(hostIp, hex("08080808"), 50000, 53, byteArrayOf(1)))
        assertEquals(before, h.sent.size)
        h.link.close()
        val after = h.sent.size
        h.link.tick(999999)
        h.link.receive(ethernet(peerMac, hostMac, 0x0800, udp(peerIp, hostIp, 40000, 8899, byteArrayOf(1))), 999999)
        h.link.transmitIp(udp(hostIp, peerIp, 8899, 40000, byteArrayOf(1)))
        assertEquals(after, h.sent.size)
        assertTrue(h.incoming.isEmpty())
    }

    @Test fun withholdsDiscoveryUntilTheAuthenticationEngineIsReady() {
        val h = bound(ready = false)
        h.link.tick(11000)
        val query = hex("000000000001000000000000075f6e6561726279045f746370056c6f63616c00000c8001")
        h.link.receive(ethernet(peerMac, hex("01005e0000fb"), 0x0800,
            udp(peerIp, hex("e00000fb"), 5353, 5353, query, 255)), 11100)
        fun answers() = h.sent.mapNotNull { EthernetPackets.parseUdp(it.copyOfRange(14, it.size)) }
            .count { it.sourcePort == 5353 }
        assertEquals(0, answers())
        h.endpointReady = true
        h.link.tick(11200)
        assertEquals(1, answers())
        h.link.receive(ethernet(peerMac, hex("01005e0000fb"), 0x0800,
            udp(peerIp, hex("e00000fb"), 5353, 5353, query, 255)), 11300)
        assertEquals(2, answers())
    }

    @Test fun rejectsCorruptIpv4BeforePassingItIntoTheTunnel() {
        val h = bound()
        val damaged = udp(peerIp, hostIp, 40000, 8899, byteArrayOf(1)).apply { this[10] = (this[10].toInt() xor 1).toByte() }
        h.link.receive(ethernet(peerMac, hostMac, 0x0800, damaged), 11000)
        assertTrue(h.incoming.isEmpty())
    }

    private fun bound(ready: Boolean = true): Harness {
        val h = Harness(hostMac, ready)
        h.link.tick(10000)
        h.link.receive(dhcp(h.lastDhcpXid(), 2), 10001)
        h.link.tick(10002)
        h.link.receive(dhcp(h.lastDhcpXid(), 5), 10003)
        return h
    }

    // Independent BOOTP, Ethernet, ARP and IPv4 wire constructors, so this tests
    // actual bootstrapping across the layer boundary rather than codec roundtrip.
    private fun dhcp(xid: ByteArray, type: Int): ByteArray {
        val bootp = ByteArray(240)
        bootp[0] = 2; bootp[1] = 1; bootp[2] = 6
        xid.copyInto(bootp, 4); hostIp.copyInto(bootp, 16); peerIp.copyInto(bootp, 20); hostMac.copyInto(bootp, 28)
        hex("63825363").copyInto(bootp, 236)
        val opts = byteArrayOf(53, 1, type.toByte(), 54, 4) + peerIp + hex("0104ffffff000304") + peerIp + hex("330400000e10ff")
        return ethernet(peerMac, broadcast, 0x0800, udp(peerIp, hex("ffffffff"), 67, 68, bootp + opts))
    }
    private fun arpReply(): ByteArray = ethernet(peerMac, hostMac, 0x0806,
        hex("0001080006040002") + peerMac + peerIp + hostMac + hostIp)
    private fun ethernet(source: ByteArray, dest: ByteArray, type: Int, body: ByteArray): ByteArray =
        (dest + source + byteArrayOf((type ushr 8).toByte(), type.toByte()) + body).let { it.copyOf(maxOf(60, it.size)) }
    private fun udp(source: ByteArray, dest: ByteArray, sport: Int, dport: Int, payload: ByteArray, ttl: Int = 64): ByteArray {
        val packet = ByteArray(28 + payload.size)
        packet[0] = 0x45; putWord(packet, 2, packet.size); packet[8] = ttl.toByte(); packet[9] = 17
        source.copyInto(packet, 12); dest.copyInto(packet, 16)
        var sum = (0 until 20 step 2).sumOf { word(packet, it) }
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        putWord(packet, 10, sum xor 65535)
        putWord(packet, 20, sport); putWord(packet, 22, dport); putWord(packet, 24, 8 + payload.size)
        payload.copyInto(packet, 28)
        return packet // UDP checksum zero is valid for IPv4.
    }
    private fun word(b: ByteArray, p: Int) = (b[p].toInt() and 255) * 256 + (b[p + 1].toInt() and 255)
    private fun putWord(b: ByteArray, p: Int, v: Int) { b[p] = (v ushr 8).toByte(); b[p + 1] = v.toByte() }
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
