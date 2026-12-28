package com.hicar.explorer

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest
import java.security.SecureRandom

/** HiChain 1.0 STS: fresh X25519 keys authenticated by the identities saved at pairing. */
internal class HiChainSts(
    private val identity: Ed25519PrivateKeyParameters,
    private val selfId: ByteArray,
    private val peerIdentity: ByteArray,
    private val peerId: ByteArray,
    private val peerEphemeral: ByteArray,
    private val peerChallenge: ByteArray,
    private val keyLength: Int
) {
    private val random = SecureRandom()
    val salt = ByteArray(16).apply { random.nextBytes(this) }
    val challenge = ByteArray(16).apply { random.nextBytes(this) }
    val publicKey = ByteArray(32)
    private val session: ByteArray
    private var complete = false

    init {
        require(peerIdentity.size == 32 && peerEphemeral.size == 32 && peerChallenge.size == 16)
        require(selfId.isNotEmpty() && peerId.isNotEmpty() && keyLength in 16..32)
        val secret = ByteArray(32)
        X25519.generatePrivateKey(random, secret)
        X25519.generatePublicKey(secret, 0, publicKey, 0)
        val shared = ByteArray(32)
        try {
            require(X25519.calculateAgreement(secret, 0, peerEphemeral, 0, shared, 0))
            session = HiChainCrypto.hkdf(shared, salt, "hichain_auth_info", 16)
        } finally {
            secret.fill(0)
            shared.fill(0)
        }
    }

    fun responseAuthData(): ByteArray {
        val digest = hash(publicKey + selfId + peerEphemeral + peerId)
        val signature = Ed25519Signer().run {
            init(true, identity)
            update(digest, 0, digest.size)
            generateSignature()
        }
        return encrypt(signature, peerChallenge)
    }

    /** Verify the saved phone identity before releasing any transport key. */
    fun finish(authData: ByteArray): Pair<ByteArray, ByteArray> {
        check(!complete)
        require(authData.size == 12 + 64 + 16)
        val signature = AesGcm.decrypt(session, authData.copyOfRange(0, 12), challenge,
            authData.copyOfRange(12, authData.size))
        val digest = hash(peerEphemeral + peerId + publicKey + selfId)
        val valid = Ed25519Signer().run {
            init(false, Ed25519PublicKeyParameters(peerIdentity, 0))
            update(digest, 0, digest.size)
            verifySignature(signature)
        }
        require(valid) { "Saved phone identity signature mismatch" }
        val result = encrypt(byteArrayOf(0), peerChallenge)
        val key = HiChainCrypto.hkdf(session, salt, "hichain_return_key", keyLength)
        complete = true
        session.fill(0)
        return result to key
    }

    private fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
        val iv = ByteArray(12).apply { random.nextBytes(this) }
        return iv + AesGcm.encrypt(session, iv, aad, plain)
    }

    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
}
