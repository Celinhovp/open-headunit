package com.hicar.explorer.usb

import java.security.SecureRandom

/** RFC 2131 bootstrap and lease maintenance; retries are driven by the session clock. */
internal class DhcpClient(private val mac: ByteArray, private val send: (ByteArray) -> Unit,
                          private val ready: (Lease) -> Unit, private val expired: () -> Unit) {
    data class Lease(val address: ByteArray, val server: ByteArray, val mask: ByteArray,
                     val gateway: ByteArray, val seconds: Long,
                     val renewalSeconds: Long = seconds / 2,
                     val rebindingSeconds: Long = seconds * 7 / 8)
    private var transaction = newTransaction()
    private var offered: Lease? = null
    private var offeredAt = 0L
    private var lease: Lease? = null
    private var acquiredAt = 0L
    private var nextSend = 0L
    private var attempt = 0

    init { require(mac.size == 6) }

    fun tick(now: Long) {
        var current = lease
        if (current != null && current.seconds != 0xffffffffL && now - acquiredAt >= current.seconds * 1000) {
            restart(); expired(); return
        }
        if (current == null && offered != null && now - offeredAt >= 60000) restart()
        current = lease
        if (now < nextSend) return
        if (current != null && (current.seconds == 0xffffffffL || now - acquiredAt < current.renewalSeconds * 1000)) return
        val rebinding = current != null && now - acquiredAt >= current.rebindingSeconds * 1000
        send(request(if (offered == null && current == null) 1 else 3, current, rebinding))
        nextSend = now + minOf(16000L, 1000L shl minOf(attempt++, 4))
        if (current != null && !rebinding) nextSend = minOf(nextSend, acquiredAt + current.rebindingSeconds * 1000)
    }

    /** Returns true for DHCP port traffic, including rejected/foreign messages. */
    fun receive(datagram: EthernetPackets.Udp, now: Long): Boolean {
        if (datagram.sourcePort != 67 || datagram.destinationPort != 68) return false
        val p = datagram.body
        if (p.size < 240 || datagram.source.size != 4 || p[0].toInt() != 2 || p[1].toInt() != 1 || p[2].toInt() != 6 ||
            EthernetPackets.u32(p, 4) != transaction || !p.copyOfRange(28, 34).contentEquals(mac) ||
            !p.copyOfRange(236, 240).contentEquals(byteArrayOf(99, 130.toByte(), 83, 99))) return true
        // This is a direct USB segment, not a BOOTP relay. Bind the server ID to
        // its actual packet source so a foreign sender cannot spoof a selected ACK.
        if (p.copyOfRange(24, 28).any { it != 0.toByte() }) return true
        val options = HashMap<Int, ByteArray>()
        var offset = 240
        var ended = false
        while (offset < p.size) {
            val code = p[offset++].toInt() and 255
            if (code == 255) { ended = true; break }
            if (code == 0) continue
            if (offset >= p.size) return true
            val length = p[offset++].toInt() and 255
            if (offset + length > p.size || options.containsKey(code)) return true
            options[code] = p.copyOfRange(offset, offset + length); offset += length
        }
        if (!ended) return true
        val type = options[53]?.singleOrNull()?.toInt() ?: return true
        val server = options[54]?.takeIf { it.size == 4 && validAddress(it) } ?: return true
        if (!server.contentEquals(datagram.source)) return true
        val current = lease
        val rebinding = current != null && now - acquiredAt >= current.rebindingSeconds * 1000
        val expectedServer = offered?.server ?: current?.server
        if (type == 6) {
            if (expectedServer != null && (expectedServer.contentEquals(server) || rebinding)) {
                val wasLeased = current != null
                restart()
                if (wasLeased) expired()
            }
            return true
        }
        if (type != 2 && type != 5) return true
        if (type == 2 && (current != null || offered != null)) return true
        if (type == 5 && (expectedServer == null || (!expectedServer.contentEquals(server) && !rebinding))) return true
        // The app network, ARP peer and Nearby socket were established for this
        // server. A replacement server requires rebuilding that whole session.
        if (type == 5 && current != null && !current.server.contentEquals(server)) {
            restart(); expired(); return true
        }
        var address = p.copyOfRange(16, 20)
        if (address.all { it == 0.toByte() }) address = current?.address ?: return true
        if (!validAddress(address)) return true
        val expectedAddress = offered?.address ?: current?.address
        if (type == 5 && expectedAddress?.contentEquals(address) != true) return true
        val mask = options[1]?.let { if (it.size != 4 || !validMask(it)) return true else it }
            ?: byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 0)
        val gateway = options[3]?.let {
            if (it.isEmpty() || it.size % 4 != 0 || !validAddress(it.copyOf(4))) return true
            it.copyOf(4)
        } ?: server
        val seconds = options[51]?.let {
            if (it.size != 4) return true
            EthernetPackets.u32(it, 0).also { n -> if (n == 0L) return true }
        } ?: 3600L
        val t1 = options[58]?.let { if (it.size != 4) return true else EthernetPackets.u32(it, 0) }
            ?: maxOf(1, seconds / 2)
        val t2 = options[59]?.let { if (it.size != 4) return true else EthernetPackets.u32(it, 0) }
            ?: maxOf(t1, seconds * 7 / 8)
        if (seconds != 0xffffffffL && (t1 !in 1..seconds || t2 !in t1..seconds)) return true
        val value = Lease(address, server, mask, gateway, seconds, t1, t2)
        if (type == 2) { offered = value; offeredAt = now; nextSend = 0; attempt = 0 }
        if (type == 5) {
            val first = current == null
            lease = value; offered = null; acquiredAt = now; nextSend = now + value.renewalSeconds * 1000; attempt = 0
            if (first) ready(value)
        }
        return true
    }

    private fun restart() {
        transaction = newTransaction()
        lease = null; offered = null; nextSend = 0; attempt = 0
    }

    private fun request(type: Int, renewal: Lease?, rebinding: Boolean): ByteArray {
        val p = ByteArray(240)
        p[0] = 1; p[1] = 1; p[2] = 6
        EthernetPackets.put32(p, 4, transaction)
        EthernetPackets.put16(p, 10, if (renewal == null || rebinding) 0x8000 else 0)
        renewal?.address?.copyInto(p, 12)
        mac.copyInto(p, 28)
        byteArrayOf(99, 130.toByte(), 83, 99).copyInto(p, 236)
        val options = java.io.ByteArrayOutputStream()
        fun option(tag: Int, bytes: ByteArray) { options.write(tag); options.write(bytes.size); options.write(bytes) }
        option(53, byteArrayOf(type.toByte())); option(61, byteArrayOf(1) + mac)
        if (renewal == null && offered != null) {
            option(50, offered!!.address); option(54, offered!!.server)
        }
        option(55, byteArrayOf(1, 3, 6, 51, 58, 59)); option(57, byteArrayOf(5, 0xdc.toByte()))
        options.write(255)
        val payload = (p + options.toByteArray()).copyOf(maxOf(300, p.size + options.size()))
        val source = renewal?.address ?: ByteArray(4)
        val dest = if (rebinding) byteArrayOf(-1, -1, -1, -1) else renewal?.server ?: byteArrayOf(-1, -1, -1, -1)
        return EthernetPackets.udp(source, dest, 68, 67, payload)
    }

    private fun validAddress(a: ByteArray) = a.size == 4 && (a[0].toInt() and 255) !in listOf(0, 127) &&
        (a[0].toInt() and 255) < 224
    private fun validMask(a: ByteArray): Boolean {
        val mask = EthernetPackets.u32(a, 0)
        val inverse = mask xor 0xffffffffL
        return mask != 0L && inverse and (inverse + 1) == 0L
    }
    private fun newTransaction() = SecureRandom().nextInt().toLong() and 0xffffffffL
}
