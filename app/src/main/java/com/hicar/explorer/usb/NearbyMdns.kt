package com.hicar.explorer.usb

import java.io.ByteArrayOutputStream

/**
 * Minimal mDNS/DNS-SD responder for the USB NCM segment.
 *
 * Publishes a `_nearby._tcp.local` service with the `ncm.ip=<local IPv4>` TXT key so a
 * Huawei phone discovers the head unit's Nearby endpoint over the USB Ethernet link.
 * Wire format is standard DNS (RFC 1035) with unicast-response (QU) support.
 */
internal class NearbyMdns(
    private val ip: ByteArray,
    suffix: String,
    private val port: Int
) {
    private val serviceName = "_nearby._tcp.local"
    private val instanceName = "hicar-$suffix"
    private val fullInstance = "$instanceName.$serviceName"
    private val hostName = "hicar-$suffix.local"

    data class Question(val name: String, val type: Int, val cls: Int)

    data class Query(
        val id: Int,
        val flags: Int,
        val questions: List<Question>,
        val unicast: Boolean,
        val legacy: Boolean
    )

    /** Parses an mDNS query; returns null if it contains no usable question. */
    fun query(body: ByteArray, sourcePort: Int): Query? {
        if (body.size < 12) return null
        val id = u16(body, 0)
        val flags = u16(body, 2)
        val count = u16(body, 4).coerceAtMost(16)
        var offset = 12
        val questions = ArrayList<Question>(count)
        var unicast = false
        for (i in 0 until count) {
            val parsed = readName(body, offset) ?: return if (questions.isEmpty()) null else {
                Query(id, flags, questions, unicast, sourcePort != 5353)
            }
            offset = parsed.second
            if (offset + 4 > body.size) break
            val type = u16(body, offset)
            val cls = u16(body, offset + 2)
            offset += 4
            unicast = unicast || (cls and 0x8000) != 0
            questions.add(Question(parsed.first.lowercase(), type, cls and 0x7FFF))
        }
        return if (questions.isEmpty()) null else Query(id, flags, questions, unicast, sourcePort != 5353)
    }

    /** Builds a DNS response (or goodbye packet) carrying the Nearby service records. */
    fun response(query: Query? = null, goodbye: Boolean = false): ByteArray {
        val ttl = if (goodbye) 0 else 120
        val records = listOf(
            rr(serviceName, TYPE_PTR, CLASS_IN, ttl, encodeName(fullInstance)),
            rr(fullInstance, TYPE_SRV, CLASS_IN, ttl,
                byteArrayOf(0, 0, (port ushr 8).toByte(), port.toByte()) + encodeName(hostName)),
            rr(fullInstance, TYPE_TXT, CLASS_IN, ttl, txtRecord()),
            rr(hostName, TYPE_A, CLASS_IN, ttl, ip.copyOf()),
            rr("_services._dns-sd._udp.local", TYPE_PTR, CLASS_IN, ttl, encodeName(serviceName))
        )
        val out = ByteArrayOutputStream()
        val questions = query?.questions.orEmpty()
        write16(out, query?.id ?: 0)
        write16(out, 0x8400) // Response + authoritative answer
        write16(out, questions.size)
        write16(out, records.size)
        write16(out, 0)
        write16(out, 0)
        for (q in questions) {
            out.write(encodeName(q.name))
            write16(out, q.type)
            write16(out, q.cls)
        }
        for (r in records) out.write(r)
        return out.toByteArray()
    }

    private fun txtRecord(): ByteArray {
        val entries = listOf(
            "ncm.ip=${EthernetPackets.ipText(ip)}",
            "n=$instanceName",
            "f=1"
        )
        val out = ByteArrayOutputStream()
        for (entry in entries) {
            val bytes = entry.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun rr(name: String, type: Int, cls: Int, ttl: Int, rdata: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeName(name))
        write16(out, type)
        write16(out, cls)
        write32(out, ttl.toLong())
        write16(out, rdata.size)
        out.write(rdata)
        return out.toByteArray()
    }

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.isNotEmpty() && bytes.size <= 63) { "Invalid DNS label: $label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun readName(data: ByteArray, start: Int): Pair<String, Int>? {
        val parts = ArrayList<String>()
        var offset = start
        var next = -1
        var jumps = 0
        while (jumps++ < 16) {
            if (offset >= data.size) return null
            val length = data[offset].toInt() and 0xFF
            if (length == 0) {
                if (next < 0) next = offset + 1
                return parts.joinToString(".") to next
            }
            if (length and 0xC0 == 0xC0) {
                if (offset + 1 >= data.size) return null
                if (next < 0) next = offset + 2
                offset = ((length and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                continue
            }
            if (length and 0xC0 != 0 || offset + 1 + length > data.size) return null
            parts.add(String(data, offset + 1, length, Charsets.US_ASCII))
            offset += 1 + length
        }
        return null
    }

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)

    private fun write16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun write32(out: ByteArrayOutputStream, v: Long) {
        write16(out, ((v ushr 16) and 0xFFFF).toInt())
        write16(out, (v and 0xFFFF).toInt())
    }

    companion object {
        const val TYPE_A = 1
        const val TYPE_PTR = 12
        const val TYPE_TXT = 16
        const val TYPE_SRV = 33
        const val CLASS_IN = 1

        /** 224.0.0.251, the mDNS IPv4 multicast group. */
        val GROUP = byteArrayOf(224.toByte(), 0.toByte(), 0.toByte(), 251.toByte())
    }
}
