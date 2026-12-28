package com.hicar.explorer.usb

/** Small IPv4/Ethernet bootstrap codec. Established TCP/UDP uses Android's IP stack. */
internal object EthernetPackets {
    val BROADCAST = ByteArray(6) { 0xff.toByte() }
    fun u16(a: ByteArray, p: Int) = ((a[p].toInt() and 255) shl 8) or (a[p + 1].toInt() and 255)
    fun u32(a: ByteArray, p: Int): Long = (0..3).fold(0L) { n, i -> (n shl 8) or (a[p + i].toLong() and 255) }
    fun put16(a: ByteArray, p: Int, n: Int) { a[p] = (n ushr 8).toByte(); a[p + 1] = n.toByte() }
    fun put32(a: ByteArray, p: Int, n: Long) { for (i in 0..3) a[p + i] = (n ushr (24 - i * 8)).toByte() }
    fun ip(text: String): ByteArray {
        val parts = text.split('.')
        require(parts.size == 4)
        return parts.map {
            require(it.isNotEmpty() && it.length <= 3 && it.all { c -> c in '0'..'9' })
            it.toInt().also { n -> require(n in 0..255) }.toByte()
        }.toByteArray()
    }
    fun ipText(a: ByteArray) = a.joinToString(".") { (it.toInt() and 255).toString() }
    fun checksum(a: ByteArray, offset: Int = 0, length: Int = a.size - offset): Int {
        require(offset in 0..a.size && length in 0..(a.size - offset))
        var sum = 0L
        var p = offset
        val end = offset + length
        while (p + 1 < end) { sum += u16(a, p); p += 2 }
        if (p < end) sum += (a[p].toInt() and 255) shl 8
        while (sum ushr 16 != 0L) sum = (sum and 65535) + (sum ushr 16)
        return sum.toInt().inv() and 65535
    }
    fun ethernet(source: ByteArray, destination: ByteArray, type: Int, body: ByteArray): ByteArray {
        require(source.size == 6 && destination.size == 6)
        require(type in 0..65535 && body.size <= 65535)
        val frame = ByteArray(maxOf(60, 14 + body.size))
        destination.copyInto(frame); source.copyInto(frame, 6)
        put16(frame, 12, type); body.copyInto(frame, 14)
        return frame
    }
    fun arp(sourceMac: ByteArray, sourceIp: ByteArray, destinationMac: ByteArray,
            destinationIp: ByteArray, reply: Boolean): ByteArray {
        require(sourceMac.size == 6 && destinationMac.size == 6 && sourceIp.size == 4 && destinationIp.size == 4)
        val body = ByteArray(28)
        put16(body, 0, 1); put16(body, 2, 0x0800); body[4] = 6; body[5] = 4
        put16(body, 6, if (reply) 2 else 1)
        sourceMac.copyInto(body, 8); sourceIp.copyInto(body, 14)
        (if (reply) destinationMac else ByteArray(6)).copyInto(body, 18)
        destinationIp.copyInto(body, 24)
        return ethernet(sourceMac, destinationMac, 0x0806, body)
    }
    fun udp(source: ByteArray, destination: ByteArray, sourcePort: Int, destinationPort: Int,
            payload: ByteArray, ttl: Int = 64): ByteArray {
        require(source.size == 4 && destination.size == 4 && payload.size <= 65507)
        require(sourcePort in 0..65535 && destinationPort in 0..65535 && ttl in 1..255)
        val packet = ByteArray(28 + payload.size)
        packet[0] = 0x45; put16(packet, 2, packet.size); packet[8] = ttl.toByte(); packet[9] = 17
        source.copyInto(packet, 12); destination.copyInto(packet, 16)
        put16(packet, 10, checksum(packet, 0, 20))
        put16(packet, 20, sourcePort); put16(packet, 22, destinationPort)
        put16(packet, 24, 8 + payload.size); payload.copyInto(packet, 28)
        val pseudo = source + destination + byteArrayOf(0, 17, ((8 + payload.size) ushr 8).toByte(), (8 + payload.size).toByte()) + packet.copyOfRange(20, packet.size)
        val sum = checksum(pseudo)
        put16(packet, 26, if (sum == 0) 65535 else sum)
        return packet
    }
    data class Udp(val source: ByteArray, val destination: ByteArray, val sourcePort: Int,
                   val destinationPort: Int, val body: ByteArray)
    fun parseUdp(packet: ByteArray): Udp? {
        if (packet.size < 28 || (packet[0].toInt() ushr 4 and 15) != 4) return null
        val header = (packet[0].toInt() and 15) * 4
        if (header < 20 || packet.size < header + 8 || packet[9].toInt() != 17) return null
        val total = u16(packet, 2)
        if (total !in (header + 8)..packet.size || (u16(packet, 6) and 0xbfff) != 0 ||
            packet[8] == 0.toByte() || checksum(packet, 0, header) != 0) return null
        val length = u16(packet, header + 4)
        if (length < 8 || header + length != total) return null
        val source = packet.copyOfRange(12, 16); val destination = packet.copyOfRange(16, 20)
        if (u16(packet, header + 6) != 0) {
            val pseudo = source + destination + byteArrayOf(0, 17, (length ushr 8).toByte(), length.toByte()) + packet.copyOfRange(header, header + length)
            if (checksum(pseudo) != 0) return null
        }
        return Udp(source, destination, u16(packet, header), u16(packet, header + 2), packet.copyOfRange(header + 8, header + length))
    }
}
