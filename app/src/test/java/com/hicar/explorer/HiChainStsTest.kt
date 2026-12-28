package com.hicar.explorer

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc7748.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class HiChainStsTest {
    private fun runClient(useWrongIdentity: Boolean) {
        val car = Ed25519PrivateKeyParameters(ByteArray(32) { 7 }, 0)
        val phone = Ed25519PrivateKeyParameters(ByteArray(32) { 9 }, 0)
        val ephemeral = ByteArray(32) { 3 }
        val phonePublic = ByteArray(32).also { X25519.generatePublicKey(ephemeral, 0, it, 0) }
        val carId = "car".toByteArray()
        val phoneId = "phone".toByteArray()
        val phoneChallenge = ByteArray(16) { 4 }
        val server = HiChainSts(car, carId, phone.generatePublicKey().encoded, phoneId,
            phonePublic, phoneChallenge, 16)
        val shared = ByteArray(32).also {
            check(X25519.calculateAgreement(ephemeral, 0, server.publicKey, 0, it, 0))
        }
        val session = HiChainCrypto.hkdf(shared, server.salt, "hichain_auth_info", 16)
        fun crypt(mode: Int, plain: ByteArray, iv: ByteArray, aad: ByteArray) =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(session, "AES"), GCMParameterSpec(128, iv))
                updateAAD(aad)
                doFinal(plain)
            }
        val serverData = server.responseAuthData()
        val signature = crypt(Cipher.DECRYPT_MODE, serverData.copyOfRange(12, serverData.size),
            serverData.copyOf(12), phoneChallenge)
        val carDigest = MessageDigest.getInstance("SHA-256").digest(server.publicKey + carId + phonePublic + phoneId)
        check(Ed25519Signer().run {
            init(false, car.generatePublicKey()); update(carDigest, 0, carDigest.size); verifySignature(signature)
        })
        val phoneDigest = MessageDigest.getInstance("SHA-256").digest(phonePublic + phoneId + server.publicKey + carId)
        val signed = Ed25519Signer().run {
            init(true, if (useWrongIdentity) car else phone)
            update(phoneDigest, 0, phoneDigest.size); generateSignature()
        }
        val iv = ByteArray(12) { 8 }
        val (result, returnedKey) = server.finish(iv + crypt(Cipher.ENCRYPT_MODE, signed, iv, server.challenge))
        assertArrayEquals(byteArrayOf(0), crypt(Cipher.DECRYPT_MODE, result.copyOfRange(12, result.size),
            result.copyOf(12), phoneChallenge))
        assertArrayEquals(HiChainCrypto.hkdf(session, server.salt, "hichain_return_key", 16), returnedKey)
    }

    @Test fun savedPhoneCompletesMutuallyAuthenticatedHandshake() = runClient(false)
    @Test(expected = IllegalArgumentException::class)
    fun differentPhoneCannotObtainSessionKey() = runClient(true)
}
