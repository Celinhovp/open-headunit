package com.hicar.explorer

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HiChain HMAC and HKDF primitives. */
internal object HiChainCrypto {
    fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: String, length: Int): ByteArray {
        require(length in 1..8160)
        val prk = hmac(salt, ikm)
        val output = ByteArray(length)
        var previous = byteArrayOf()
        var offset = 0
        var counter = 1
        while (offset < length) {
            previous = hmac(prk, previous + info.toByteArray(Charsets.UTF_8) + counter.toByte())
            val count = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, output, offset, count)
            offset += count
            counter++
        }
        prk.fill(0)
        return output
    }

    fun isoSessionKey(psk: ByteArray, phoneRandom: ByteArray, carRandom: ByteArray) =
        hkdf(psk, phoneRandom + carRandom, "hichain_iso_session_key", 32)

    fun isoReturnKey(sessionKey: ByteArray, phoneRandom: ByteArray, carRandom: ByteArray, length: Int) =
        hkdf(sessionKey, phoneRandom + carRandom, "hichain_return_key", length)
}
