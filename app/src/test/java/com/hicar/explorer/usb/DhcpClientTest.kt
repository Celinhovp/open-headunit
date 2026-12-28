package com.hicar.explorer.usb

import org.junit.Assert.*
import org.junit.Test

class DhcpClientTest {
    private val mac = byteArrayOf(2, 3, 4, 5, 6, 7)
    private val server = byteArrayOf(192.toByte(), 168.toByte(), 66, 1)
    private val address = byteArrayOf(192.toByte(), 168.toByte(), 66, 2)
    private val other = byteArrayOf(192.toByte(), 168.toByte(), 66, 9)
    private val broadcasts = byteArrayOf(-1, -1, -1, -1)

    private class Session(val mac: ByteArray) {
        val sent = ArrayList<ByteArray>()
        val leases = ArrayList<DhcpClient.Lease>()
        var expired = 0
        val client = DhcpClient(mac, { sent.add(it) }, { leases.add(it) }, { expired++ })
        fun last() = requireNotNull(EthernetPackets.parseUdp(sent.last()))
        fun xid() = last().body.copyOfRange(4, 8)
    }

    @Test fun discoversRequestsSelectedOfferAndAcceptsMatchingAck() {
        val s = Session(mac)
        s.client.tick(0)
        val discover = s.last()
        assertArrayEquals(ByteArray(4), discover.source)
        assertArrayEquals(broadcasts, discover.destination)
        assertEquals(1, option(discover.body, 53)?.single()?.toInt())
        assertEquals(0x8000, EthernetPackets.u16(discover.body, 10))
        s.client.receive(reply(s.xid(), 2), 10)
        s.client.tick(10)
        val request = s.last()
        assertEquals(3, option(request.body, 53)?.single()?.toInt())
        assertArrayEquals(address, option(request.body, 50))
        assertArrayEquals(server, option(request.body, 54))
        s.client.receive(reply(s.xid(), 5), 20)
        assertEquals(1, s.leases.size)
        assertArrayEquals(address, s.leases.single().address)
        assertEquals(8, s.leases.single().seconds)
    }

    @Test fun rejectsForeignTransactionSourceMacAndUnexpectedAckAddress() {
        val s = Session(mac); s.client.tick(0)
        s.client.receive(reply(s.xid().apply { this[0] = (this[0].toInt() xor 1).toByte() }, 2), 0)
        s.client.receive(reply(s.xid(), 2, source = other), 0)
        s.client.receive(reply(s.xid(), 2, clientMac = ByteArray(6)), 0)
        s.client.tick(1000)
        assertEquals(1, option(s.last().body, 53)?.single()?.toInt())
        s.client.receive(reply(s.xid(), 2), 1001); s.client.tick(1001)
        s.client.receive(reply(s.xid(), 5, source = other), 1002)
        s.client.receive(reply(s.xid(), 5, yiaddr = other), 1002)
        assertTrue(s.leases.isEmpty())
        s.client.receive(reply(s.xid(), 5), 1002)
        assertEquals(1, s.leases.size)
    }

    @Test fun renewsAtT1RebindsAtT2AndExpiresActualShortLease() {
        val s = bound()
        s.client.tick(2019); assertEquals(2, s.sent.size)
        s.client.tick(2020)
        val renewal = s.last()
        assertArrayEquals(address, renewal.source)
        assertArrayEquals(server, renewal.destination)
        assertArrayEquals(address, renewal.body.copyOfRange(12, 16))
        assertNull(option(renewal.body, 50)); assertNull(option(renewal.body, 54))
        s.client.tick(6020)
        assertArrayEquals(broadcasts, s.last().destination)
        s.client.tick(8020)
        assertEquals(1, s.expired)
        s.client.tick(8021)
        assertEquals(1, option(s.last().body, 53)?.single()?.toInt())
        assertArrayEquals(ByteArray(4), s.last().source)
    }

    @Test fun renewalAckCanOmitYiaddrAndRefreshesLeaseWithoutSecondReady() {
        val s = bound(); s.client.tick(2020)
        s.client.receive(reply(s.xid(), 5, yiaddr = ByteArray(4)), 2021)
        s.client.tick(8020)
        assertEquals(0, s.expired)
        assertEquals(1, s.leases.size)
        s.client.tick(10021)
        assertEquals(1, s.expired)
    }

    @Test fun selectedNakResetsButForeignNakDoesNotExpireLease() {
        val s = bound(); s.client.tick(2020)
        s.client.receive(reply(s.xid(), 6, source = other), 2021)
        assertEquals(0, s.expired)
        s.client.receive(reply(s.xid(), 6), 2022)
        assertEquals(1, s.expired)
        s.client.tick(2023)
        assertEquals(1, option(s.last().body, 53)?.single()?.toInt())
    }

    @Test fun serverReplacementAtRebindingRequiresNetworkRebuild() {
        val s = bound(); s.client.tick(6020)
        s.client.receive(reply(s.xid(), 5, source = other, serverId = other), 6021)
        assertEquals(1, s.expired)
        assertEquals(1, s.leases.size)
        s.client.tick(6022)
        assertEquals(1, option(s.last().body, 53)?.single()?.toInt())
    }

    @Test fun rejectsMalformedOptionsAndUnsolicitedAck() {
        val s = Session(mac); s.client.tick(0)
        s.client.receive(reply(s.xid(), 5), 10)
        assertTrue(s.leases.isEmpty())
        val offer = reply(s.xid(), 2)
        s.client.receive(offer.copy(body = offer.body.copyOf(offer.body.size - 1)), 10)
        s.client.tick(1000)
        assertEquals(1, option(s.last().body, 53)?.single()?.toInt())
    }

    private fun bound(): Session {
        val s = Session(mac); s.client.tick(0)
        s.client.receive(reply(s.xid(), 2), 10); s.client.tick(10)
        s.client.receive(reply(s.xid(), 5), 20)
        return s
    }

    // Independently constructed BOOTREPLY fields/options, without calling the
    // implementation's request builder or IPv4 parser to form the fixture.
    private fun reply(xid: ByteArray, type: Int, source: ByteArray = server,
                      yiaddr: ByteArray = address, clientMac: ByteArray = mac,
                      serverId: ByteArray = server): EthernetPackets.Udp {
        val p = ByteArray(240)
        p[0] = 2; p[1] = 1; p[2] = 6
        xid.copyInto(p, 4); yiaddr.copyInto(p, 16); server.copyInto(p, 20); clientMac.copyInto(p, 28)
        byteArrayOf(99, 130.toByte(), 83, 99).copyInto(p, 236)
        val options = byteArrayOf(53, 1, type.toByte(), 54, 4) + serverId +
            byteArrayOf(1, 4, -1, -1, -1, 0, 3, 4) + server +
            byteArrayOf(51, 4, 0, 0, 0, 8, 58, 4, 0, 0, 0, 2, 59, 4, 0, 0, 0, 6, -1)
        return EthernetPackets.Udp(source, broadcasts, 67, 68, p + options)
    }

    private fun option(body: ByteArray, wanted: Int): ByteArray? {
        var p = 240
        while (p < body.size) {
            val tag = body[p++].toInt() and 255
            if (tag == 255) return null
            if (tag == 0) continue
            val length = body[p++].toInt() and 255
            if (tag == wanted) return body.copyOfRange(p, p + length)
            p += length
        }
        return null
    }
}
