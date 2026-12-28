package com.hicar.explorer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class AesGcmTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun jca(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(input)
        }

    @Test fun matchesNistGcmKnownAnswers() {
        val key = ByteArray(16)
        val iv = ByteArray(12)
        val emptyTag = hex("58e2fccefa7e3061367f1d57a4e7455a")
        assertArrayEquals(emptyTag, AesGcm.encrypt(key, iv, byteArrayOf(), byteArrayOf()))
        assertArrayEquals(byteArrayOf(), AesGcm.decrypt(key, iv, byteArrayOf(), emptyTag))
        val expected = hex("0388dace60b6a392f328c2b971b2fe78ab6e47d42cec13bdf53a67b21257bddf")
        assertArrayEquals(expected, AesGcm.encrypt(key, iv, byteArrayOf(), ByteArray(16)))
        assertArrayEquals(ByteArray(16), AesGcm.decrypt(key, iv, byteArrayOf(), expected))
    }

    @Test fun exchangesProtocolAndStoragePayloadsWithIndependentJcaImplementation() {
        // Covers the 128-bit HiChain key and the 256-bit trust-store wrapping payload.
        for (keySize in listOf(16, 24, 32)) {
            val key = ByteArray(keySize) { (it * 7).toByte() }
            for (length in listOf(0, 1, 16, 64, 513)) {
                val nonce = ByteArray(12) { (it + length).toByte() }
                for (aad in listOf(byteArrayOf(), "hichain_exchange_request".toByteArray(), ByteArray(16) { 7 })) {
                    val plain = ByteArray(length) { (it * 13).toByte() }
                    val independent = jca(Cipher.ENCRYPT_MODE, key, nonce, aad, plain)
                    assertArrayEquals(independent, AesGcm.encrypt(key, nonce, aad, plain))
                    assertArrayEquals(plain, AesGcm.decrypt(key, nonce, aad, independent))
                    assertArrayEquals(plain, jca(Cipher.DECRYPT_MODE, key, nonce, aad,
                        AesGcm.encrypt(key, nonce, aad, plain)))
                }
            }
        }
    }

    @Test fun rejectsChangedTagCiphertextAadNonceOrKey() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = "hichain_exchange_response".toByteArray()
        val encrypted = jca(Cipher.ENCRYPT_MODE, key, nonce, aad, ByteArray(64) { 3 })
        fun rejects(keyArg: ByteArray = key, nonceArg: ByteArray = nonce,
                    aadArg: ByteArray = aad, dataArg: ByteArray = encrypted) {
            try {
                AesGcm.decrypt(keyArg, nonceArg, aadArg, dataArg)
                fail("Modified authenticated data must not be released")
            } catch (_: GeneralSecurityException) { }
        }
        rejects(dataArg = encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        rejects(dataArg = encrypted.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() })
        rejects(aadArg = byteArrayOf())
        rejects(nonceArg = ByteArray(12))
        rejects(keyArg = ByteArray(32))
        rejects(dataArg = encrypted.copyOf(15))
    }
}
