@file:Suppress("NewApi", "InlinedApi") // Guarded by the API 21 gate in HiCarProjectionActivity / services

package com.hicar.explorer

import android.content.Context
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.util.AtomicFile
import android.util.Base64
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.Cipher
import javax.security.auth.x500.X500Principal

/** Durable identities, encrypted with a device-local AndroidKeyStore wrapping key. */
internal class HiChainTrustStore(private val context: Context) {
    private val file = AtomicFile(File(
        if (Build.VERSION.SDK_INT >= 21) context.noBackupFilesDir else context.filesDir,
        "hichain-trust-v1.enc"
    ))
    private val alias = "hicar_hichain_trust_v1"
    private var cached: JSONObject? = null

    @Synchronized
    fun selfId(fallback: String): ByteArray {
        val data = JSONObject(data().toString())
        if (!data.has("selfId")) {
            data.put("selfId", fallback)
            save(data)
        }
        return data.getString("selfId").toByteArray(Charsets.UTF_8)
    }

    @Synchronized
    fun identity(): Ed25519PrivateKeyParameters {
        val data = JSONObject(data().toString())
        if (!data.has("identitySeed")) {
            data.put("identitySeed", encode(ByteArray(32).apply { SecureRandom().nextBytes(this) }))
            save(data)
        }
        return Ed25519PrivateKeyParameters(decode(data.getString("identitySeed")), 0)
    }

    @Synchronized
    fun rememberPeer(authId: ByteArray, publicKey: ByteArray) {
        require(authId.isNotEmpty() && publicKey.size == 32)
        val data = JSONObject(data().toString())
        val peers = data.optJSONObject("peers") ?: JSONObject().also { data.put("peers", it) }
        peers.put(encode(authId), encode(publicKey))
        save(data) // Commit before completing the binding response, including process death.
    }

    @Synchronized
    fun peerPublicKey(authId: ByteArray): ByteArray? {
        val key = data().optJSONObject("peers")?.optString(encode(authId), "") ?: return null
        return if (key.isEmpty()) null else decode(key)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Suppress("DEPRECATION")
    private fun ensureWrappingKey() {
        if (keyStore().containsAlias(alias)) return
        // RSA wrapping also works on API 19, where AES AndroidKeyStore keys do not.
        val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }.time
        val spec = KeyPairGeneratorSpec.Builder(context)
            .setAlias(alias).setSubject(X500Principal("CN=HiCar trust"))
            .setSerialNumber(BigInteger.ONE).setStartDate(java.util.Date())
            .setEndDate(end).setKeySize(2048).build()
        KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
    }

    private fun data(): JSONObject {
        cached?.let { return it }
        val encrypted = try {
            file.openRead().use { it.readBytes() }
        } catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw e
            return JSONObject().also { cached = it }
        }
        val envelope = JSONObject(String(encrypted, Charsets.UTF_8))
        val privateKey = keyStore().getKey(alias, null)
            ?: error("HiCar trust key is unavailable; existing trust has been preserved")
        val aes = Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.DECRYPT_MODE, privateKey)
            doFinal(decode(envelope.getString("wrappedKey")))
        }
        try {
            val plain = AesGcm.decrypt(aes, decode(envelope.getString("iv")), byteArrayOf(),
                decode(envelope.getString("ciphertext")))
            return JSONObject(String(plain, Charsets.UTF_8)).also { cached = it }
        } finally { aes.fill(0) }
    }

    private fun save(data: JSONObject) {
        ensureWrappingKey()
        val aes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        try {
            val wrapped = Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
                init(Cipher.ENCRYPT_MODE, keyStore().getCertificate(alias).publicKey)
                doFinal(aes)
            }
            val iv = ByteArray(12).apply { SecureRandom().nextBytes(this) }
            val envelope = JSONObject().put("wrappedKey", encode(wrapped)).put("iv", encode(iv))
                .put("ciphertext", encode(AesGcm.encrypt(aes, iv, byteArrayOf(),
                    data.toString().toByteArray(Charsets.UTF_8))))
            val out = file.startWrite()
            try {
                out.write(envelope.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
                cached = data
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        } finally { aes.fill(0) }
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)
}
