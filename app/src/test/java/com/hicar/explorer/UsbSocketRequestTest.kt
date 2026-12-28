package com.hicar.explorer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class UsbSocketRequestTest {
    @Test fun fixturePreservesIdentityAndReturnsActualListenerPort() {
        // channel6, business19, UTF8 tag8 "Ze****kr", TCP1.
        val request = hex("8693885a652a2a2a2a6b7281")
        val parsed = UsbSocketRequest.parse(request)
        assertEquals(19, parsed.businessId)
        assertArrayEquals("Ze****kr".toByteArray(), parsed.tag)
        assertArrayEquals(hex("848f807bce8693885a652a2a2a2a6b7281"), parsed.response(10107))
    }

    @Test fun offeredTcpAndUdpSelectsOnlyTcp() {
        val request = UsbSocketRequest.parse(hex("8693885a652a2a2a2a6b7283"))
        assertEquals(3, request.protocolMask)
        assertArrayEquals(hex("848f807bce8693885a652a2a2a2a6b7281"), request.response(10107))
    }

    @Test fun rejectsUnsupportedChannelProtocolsAndExtensions() {
        listOf("83938081", "86938082", "86938080", "8693808180",
            "869389616281", "060000000000").forEach { fixture ->
            assertThrows(IOException::class.java) { UsbSocketRequest.parse(hex(fixture)) }
        }
        val valid = UsbSocketRequest.parse(hex("86938081"))
        assertThrows(IllegalArgumentException::class.java) { valid.response(0) }
        assertThrows(IllegalArgumentException::class.java) { valid.response(65536) }
    }

    @Test fun utf8TagBytesAreRetainedWithoutCharacterCountChanges() {
        val request = UsbSocketRequest.parse(hex("869386e8bd a6e69cba81".replace(" ", "")))
        assertArrayEquals("车机".toByteArray(Charsets.UTF_8), request.tag)
        assertArrayEquals(hex("848c80bb869386e8bda6e69cba81"), request.response(59))
    }

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
