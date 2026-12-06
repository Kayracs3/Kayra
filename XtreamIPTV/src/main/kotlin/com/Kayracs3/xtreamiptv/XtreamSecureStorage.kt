package com.Kayracs3.xtreamiptv

import android.content.Context
import android.security.KeyPairGeneratorSpec
import android.util.Base64
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/**
 * Encrypts saved IPTV credentials with a per-install Android Keystore RSA key.
 * AES-GCM encrypts the profile JSON; RSA only wraps the random AES key.
 */
internal object XtreamSecureStorage {
    const val PREFIX = "enc:v1:"
    private const val KEY_ALIAS = "kayra_xtream_profile_key"

    @Synchronized
    private fun keyPair(context: Context): KeyPair {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
        val certificate = keyStore.getCertificate(KEY_ALIAS)
        if (privateKey != null && certificate != null) {
            return KeyPair(certificate.publicKey, privateKey)
        }

        val start = Calendar.getInstance()
        val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }
        val spec = KeyPairGeneratorSpec.Builder(context.applicationContext)
            .setAlias(KEY_ALIAS)
            .setSubject(X500Principal("CN=Kayra Xtream IPTV"))
            .setSerialNumber(BigInteger.ONE)
            .setStartDate(start.time)
            .setEndDate(end.time)
            .setKeySize(2048)
            .build()

        val generator = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore")
        generator.initialize(spec)
        return generator.generateKeyPair()
    }

    fun encrypt(context: Context, plainText: String): String {
        val pair = keyPair(context)
        val aesKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
        aesCipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(aesKey, "AES")
        )
        val encrypted = aesCipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

        val rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsaCipher.init(Cipher.ENCRYPT_MODE, pair.public)
        val wrappedKey = rsaCipher.doFinal(aesKey)

        val output = ByteBuffer.allocate(4 + wrappedKey.size + 1 + aesCipher.iv.size + encrypted.size)
        output.putInt(wrappedKey.size)
        output.put(wrappedKey)
        output.put(aesCipher.iv.size.toByte())
        output.put(aesCipher.iv)
        output.put(encrypted)
        return PREFIX + Base64.encodeToString(output.array(), Base64.NO_WRAP)
    }

    fun decrypt(context: Context, stored: String): String {
        require(stored.startsWith(PREFIX)) { "Şifreli profil verisinin sürümü tanınmıyor." }
        val payload = Base64.decode(stored.removePrefix(PREFIX), Base64.DEFAULT)
        val input = ByteBuffer.wrap(payload)
        require(input.remaining() >= 4) { "Şifreli profil verisi eksik." }

        val wrappedSize = input.int
        require(wrappedSize in 128..4096 && input.remaining() > wrappedSize) {
            "Şifreli profil anahtarı geçersiz."
        }
        val wrappedKey = ByteArray(wrappedSize)
        input.get(wrappedKey)

        val ivSize = input.get().toInt() and 0xff
        require(ivSize in 12..16 && input.remaining() > ivSize + 16) {
            "Şifreli profil verisinin doğrulama bilgisi eksik."
        }
        val iv = ByteArray(ivSize)
        input.get(iv)
        val encrypted = ByteArray(input.remaining())
        input.get(encrypted)

        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("IPTV şifreleme anahtarı bu cihazda bulunamadı.")

        val rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsaCipher.init(Cipher.DECRYPT_MODE, privateKey)
        val aesKey = rsaCipher.doFinal(wrappedKey)

        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
        aesCipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            GCMParameterSpec(128, iv)
        )
        return String(aesCipher.doFinal(encrypted), Charsets.UTF_8)
    }
}
