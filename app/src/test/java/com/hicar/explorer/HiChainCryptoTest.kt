package com.hicar.explorer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HiChainCryptoTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    @Test fun isoKeysMatchIndependentHmacHkdfReference() {
        val shared = hex("5166f24a6918368e2af831a4affadd97af0ac326bdf143596c045967cc00230e")
        val psk = HiChainCrypto.hmac(shared, ByteArray(32) { it.toByte() })
        assertArrayEquals(hex("ded2dc27e48681c276a7bd49b57b9182ca9692c2449e92fa22505d58402f275c"), psk)
        val phoneRandom = ByteArray(16) { it.toByte() }
        val carRandom = ByteArray(16) { (it + 16).toByte() }
        val session = HiChainCrypto.isoSessionKey(psk, phoneRandom, carRandom)
        assertArrayEquals(hex("085849c0db43c7331ebd8dc66748dec62dd4c3a4bb523d0a62d903ca9755f1cf"), session)
        assertArrayEquals(hex("f1e3f2ab671378223cb024d1bd5866cc"),
            HiChainCrypto.isoReturnKey(session, phoneRandom, carRandom, 16))
        assertFalse(session.contentEquals(HiChainCrypto.isoSessionKey(psk, carRandom, phoneRandom)))
    }
}
