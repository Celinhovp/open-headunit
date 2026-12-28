package com.hicar.explorer

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.GeneralSecurityException

/**
 * AES-GCM from the bundled lightweight implementation, independent of Android's
 * JCA providers. KitKat's system provider cannot accept our GCMParameterSpec/AAD.
 * The wire/storage format stays ciphertext followed by the 128-bit tag.
 */
internal object AesGcm {
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8

    fun encrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        crypt(true, key, nonce, aad, plaintext)

    fun decrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertextWithTag: ByteArray): ByteArray =
        crypt(false, key, nonce, aad, ciphertextWithTag)

    private fun crypt(
        encrypt: Boolean,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        input: ByteArray
    ): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "Invalid AES key length" }
        require(nonce.size == 12) { "HiChain AES-GCM requires a 12-byte nonce" }
        if (!encrypt && input.size < TAG_BYTES) throw GeneralSecurityException("Truncated AES-GCM data")

        // Use a fresh instance for every message; no provider registration or
        // platform GCM classes are needed, including during trust-store reads.
        val cipher = GCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(encrypt, AEADParameters(KeyParameter(key), TAG_BITS, nonce, aad))
        val output = ByteArray(cipher.getOutputSize(input.size))
        try {
            val processed = cipher.processBytes(input, 0, input.size, output, 0)
            val finalSize = cipher.doFinal(output, processed)
            // Do not expose any decrypted bytes until the tag has been verified.
            return output.copyOf(processed + finalSize)
        } catch (e: InvalidCipherTextException) {
            throw GeneralSecurityException("AES-GCM authentication failed", e)
        } finally {
            output.fill(0)
            cipher.reset()
        }
    }
}
