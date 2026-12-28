package com.hicar.explorer.usb

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Ethernet bootstrap/ARP and mDNS; forwards ordinary IP intact to the app's IP stack. */
internal class UsbEthernetLink(
    private val mac: ByteArray,
    private val sendFrame: (ByteArray) -> Unit,
    private val leased: (DhcpClient.Lease) -> Unit,
    private val receiveIp: (ByteArray) -> Unit,
    private val failed: (String) -> Unit,
    private val endpointReady: () -> Boolean = { true }
) : Closeable {
    @Volatile private var lease: DhcpClient.Lease? = null
    private val neighbors = ConcurrentHashMap<String, ByteArray>()
    private val pending = ArrayDeque<ByteArray>()
    private var mdns: NearbyMdns? = null
    private var nextAnnouncement = 0L
    private var announcementCount = 0
    private var lastProbe = 0L
    private var lastQueryReply = 0L
    private var arpProbeSent = false
    private var startTime = 0L
    private var observedPeerIp: ByteArray? = null
    private var observedPeerConfirmed = false
    @Volatile private var closed = false
    private val dhcp = DhcpClient(mac, { packet ->
        val target = packet.copyOfRange(16, 20)
        val destination = neighbors[EthernetPackets.ipText(target)] ?: EthernetPackets.BROADCAST
        sendFrame(EthernetPackets.ethernet(mac, destination, 0x0800, packet))
    }, { assigned ->
        lease = assigned
        mdns = NearbyMdns(assigned.address, mac.takeLast(3).joinToString("") { "%02x".format(it) }, 8899)
        leased(assigned)
        nextAnnouncement = 0
    }, { failed("USB 地址租约失效，请重新连接") })

    fun tick(now: Long) {
        if (closed) return
        if (startTime == 0L) startTime = now
        dhcp.tick(now)
        if (lease == null && observedPeerConfirmed && observedPeerIp != null && now - startTime >= 2500L) {
            val peer = observedPeerIp!!
            val addr = byteArrayOf(peer[0], peer[1], peer[2], if ((peer[3].toInt() and 255) == 100) 101 else 100)
            val fallback = DhcpClient.Lease(addr, peer, byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 0), peer, 3600L)
            lease = fallback
            mdns = NearbyMdns(fallback.address, mac.takeLast(3).joinToString("") { "%02x".format(it) }, 8899)
            leased(fallback)
            nextAnnouncement = 0
        }
        val assigned = lease ?: return
        if (endpointReady() && now >= nextAnnouncement) {
            sendDns(mdns!!.response(), NearbyMdns.GROUP, byteArrayOf(1, 0, 0x5e, 0, 0, 0xfb.toByte()), 5353)
            nextAnnouncement = now + when (announcementCount++) { 0 -> 1000L; 1 -> 3000L; else -> 60000L }
        }
        val key = EthernetPackets.ipText(assigned.server)
        if (!neighbors.containsKey(key) && now - lastProbe >= 1000) {
            lastProbe = now
            sendFrame(EthernetPackets.arp(mac, assigned.address, EthernetPackets.BROADCAST, assigned.server, false))
        }
    }

    fun receive(frame: ByteArray, now: Long) {
        if (closed || frame.size < 14) return
        when (EthernetPackets.u16(frame, 12)) {
            0x0806 -> {
                if (frame.size < 42 || EthernetPackets.u16(frame, 14) != 1 || EthernetPackets.u16(frame, 16) != 0x0800 ||
                    frame[18].toInt() != 6 || frame[19].toInt() != 4) return
                val operation = EthernetPackets.u16(frame, 20)
                if (operation != 1 && operation != 2) return
                val senderMac = frame.copyOfRange(22, 28)
                val senderIp = frame.copyOfRange(28, 32)
                if (senderMac[0].toInt() and 1 != 0 || senderMac.all { it == 0.toByte() } ||
                    !senderMac.contentEquals(frame.copyOfRange(6, 12))) return
                val assigned = lease
                if (assigned == null && operation == 2 && observedPeerIp != null && senderIp.contentEquals(observedPeerIp)) {
                    observedPeerConfirmed = true
                    learn(senderIp, senderMac)
                }
                if (assigned != null && senderIp.contentEquals(assigned.address) && !senderMac.contentEquals(mac)) {
                    failed("USB 网络地址冲突，请重新连接"); return
                }
                if (assigned != null && senderIp.contentEquals(assigned.server)) learn(senderIp, senderMac)
                if (assigned != null && operation == 1 && frame.copyOfRange(38, 42).contentEquals(assigned.address))
                    sendFrame(EthernetPackets.arp(mac, assigned.address, senderMac, senderIp, true))
            }
            0x0800 -> {
                if (frame.size < 34 || frame[14].toInt() ushr 4 and 15 != 4) return
                val length = EthernetPackets.u16(frame, 16)
                if (length < 20 || length > frame.size - 14) return
                val packet = frame.copyOfRange(14, 14 + length)
                val headerLength = (packet[0].toInt() and 15) * 4
                if (headerLength !in 20..packet.size || EthernetPackets.checksum(packet, 0, headerLength) != 0 || packet[8] == 0.toByte()) return
                val udp = EthernetPackets.parseUdp(packet)
                if (udp != null && dhcp.receive(udp, now)) return
                if (lease == null && !arpProbeSent) {
                    val srcIp = packet.copyOfRange(12, 16)
                    if ((srcIp[0].toInt() and 255) == 192 && (srcIp[1].toInt() and 255) == 168) {
                        arpProbeSent = true
                        observedPeerIp = srcIp
                        val probeIp = byteArrayOf(srcIp[0], srcIp[1], srcIp[2], if ((srcIp[3].toInt() and 255) == 100) 101 else 100)
                        sendFrame(EthernetPackets.arp(mac, probeIp, EthernetPackets.BROADCAST, srcIp, false))
                    }
                }
                val assigned = lease ?: return
                val source = packet.copyOfRange(12, 16)
                // This is a dedicated point-to-point link; only its DHCP peer enters the IP stack.
                if (!source.contentEquals(assigned.server)) return
                learn(source, frame.copyOfRange(6, 12))
                if (udp != null && udp.destinationPort == 5353) {
                    val query = mdns?.query(udp.body, udp.sourcePort)
                    if (endpointReady() && query != null && now - lastQueryReply >= 100) {
                        lastQueryReply = now
                        sendDns(mdns!!.response(query), if (query.unicast) source else NearbyMdns.GROUP,
                            if (query.unicast) frame.copyOfRange(6, 12) else byteArrayOf(1, 0, 0x5e, 0, 0, 0xfb.toByte()),
                            if (query.legacy) udp.sourcePort else 5353)
                    }
                    return
                }
                if (packet.copyOfRange(16, 20).contentEquals(assigned.address)) receiveIp(packet)
            }
        }
    }

    fun transmitIp(packet: ByteArray) {
        if (closed || packet.size < 20 || packet.size > 1500) return
        val assigned = lease ?: return
        if (!packet.copyOfRange(12, 16).contentEquals(assigned.address) ||
            !packet.copyOfRange(16, 20).contentEquals(assigned.server)) return
        val destination = neighbors[EthernetPackets.ipText(assigned.server)]
        if (destination == null) {
            synchronized(pending) {
                if (pending.size >= 64) pending.removeFirst()
                pending.addLast(packet.copyOf())
            }
        } else sendFrame(EthernetPackets.ethernet(mac, destination, 0x0800, packet))
    }

    private fun learn(ip: ByteArray, address: ByteArray) {
        if (ip.all { it == 0.toByte() } || address[0].toInt() and 1 != 0) return
        neighbors[EthernetPackets.ipText(ip)] = address
        val current = lease ?: return
        if (ip.contentEquals(current.server)) {
            val packets = synchronized(pending) { pending.toList().also { pending.clear() } }
            packets.forEach { sendFrame(EthernetPackets.ethernet(mac, address, 0x0800, it)) }
        }
    }

    private fun sendDns(body: ByteArray, destination: ByteArray, destinationMac: ByteArray, port: Int) {
        val assigned = lease ?: return
        sendFrame(EthernetPackets.ethernet(mac, destinationMac, 0x0800,
            EthernetPackets.udp(assigned.address, destination, 5353, port, body, 255)))
    }

    override fun close() = close(announce = true)

    fun closeWithoutAnnouncement() = close(announce = false)

    private fun close(announce: Boolean) {
        if (closed) return
        try { if (announce && lease != null) sendDns(mdns!!.response(goodbye = true), NearbyMdns.GROUP, byteArrayOf(1, 0, 0x5e, 0, 0, 0xfb.toByte()), 5353) } catch (_: Exception) {}
        closed = true
        synchronized(pending) { pending.clear() }
        neighbors.clear()
    }
}
