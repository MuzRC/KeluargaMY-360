package com.muzrc.keluargamy360.util

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoHelper {

    private const val AES_ALGORITHM = "AES/GCM/NoPadding"
    private const val GCM_TAG_LENGTH = 128
    private const val GCM_TAG_BYTES = GCM_TAG_LENGTH / 8
    private const val GCM_IV_LENGTH = 12
    // Dikekalkan 65536 bagi memastikan keserasian 100% dengan kumpulan keluarga sedia ada di Firestore
    private const val PBKDF2_ITERATIONS = 65536
    private const val KEY_SIZE = 256
    private const val AES_KEY_BYTES = KEY_SIZE / 8
    private const val MIN_SALT_BYTES = 8

    private val secureRandom = SecureRandom()

    data class EncryptedPayload(
        val ciphertextBase64: String,
        val ivBase64: String
    )

    /**
     * Mengesahkan rentetan Base64 mewakili kunci AES-256 yang sah (tepat 32 bait).
     */
    fun isValidMasterKey(base64Key: String?): Boolean {
        if (base64Key.isNullOrBlank()) return false
        var decoded: ByteArray? = null
        return try {
            decoded = Base64.decode(base64Key.trim(), Base64.DEFAULT)
            decoded.size == AES_KEY_BYTES
        } catch (_: Exception) {
            false
        } finally {
            decoded?.fill(0)
        }
    }

    /**
     * Menjana Kunci Utama Keluarga (AES-256) baharu dalam format Base64.
     */
    fun generateFamilyMasterKey(): String {
        val keyGen = KeyGenerator.getInstance("AES")
        keyGen.init(KEY_SIZE, secureRandom)
        val secretKey = keyGen.generateKey()
        val encoded = secretKey.encoded
        return try {
            Base64.encodeToString(encoded, Base64.NO_WRAP)
        } finally {
            encoded.fill(0)
        }
    }

    /**
     * Menyulitkan teks (cth: "5.3473|115.7455|45.0|88|false") menggunakan Kunci Keluarga.
     */
    fun encrypt(plainText: String, base64Key: String): EncryptedPayload {
        val keyBytes = Base64.decode(base64Key.trim(), Base64.DEFAULT)
        return try {
            encryptWithKeyBytes(plainText, keyBytes)
        } finally {
            keyBytes.fill(0)
        }
    }

    /**
     * Menyahsulit teks tersulit kembali kepada koordinat asal.
     */
    fun decrypt(ciphertextBase64: String, ivBase64: String, base64Key: String): String? {
        if (ciphertextBase64.isBlank() || ivBase64.isBlank() || base64Key.isBlank()) return null
        var keyBytes: ByteArray? = null
        return try {
            keyBytes = Base64.decode(base64Key.trim(), Base64.DEFAULT)
            decryptWithKeyBytes(ciphertextBase64, ivBase64, keyBytes)
        } catch (_: Exception) {
            null
        } finally {
            keyBytes?.fill(0)
        }
    }

    /**
     * Membungkus Kunci Keluarga menggunakan PIN Keselamatan Kumpulan sebelum disimpan ke Firestore
     * supaya hanya ahli yang tahu PIN boleh menyahsulit Kunci Keluarga.
     */
    fun wrapKeyWithPin(familyKeyBase64: String, pin: String, saltBase64: String): EncryptedPayload {
        require(pin.isNotEmpty()) { "PIN Keselamatan tidak boleh kosong." }
        require(isValidMasterKey(familyKeyBase64)) { "Kunci utama keluarga AES-256 tidak sah." }
        val derivedKeyBytes = deriveKeyBytesFromPin(pin, saltBase64)
        return try {
            encryptWithKeyBytes(familyKeyBase64.trim(), derivedKeyBytes)
        } finally {
            derivedKeyBytes.fill(0)
        }
    }

    /**
     * Membuka Kunci Keluarga menggunakan PIN Keselamatan Kumpulan.
     * Memulangkan null dengan selamat sekiranya PIN salah, salt rosak, atau kunci hasil tidak sah.
     */
    fun unwrapKeyWithPin(
        wrappedKeyBase64: String,
        ivBase64: String,
        pin: String,
        saltBase64: String
    ): String? {
        if (wrappedKeyBase64.isBlank() || ivBase64.isBlank() || pin.isEmpty() || saltBase64.isBlank()) {
            return null
        }
        var derivedKeyBytes: ByteArray? = null
        return try {
            derivedKeyBytes = deriveKeyBytesFromPin(pin, saltBase64)
            val unwrapped = decryptWithKeyBytes(wrappedKeyBase64, ivBase64, derivedKeyBytes)
            unwrapped?.takeIf { isValidMasterKey(it) }
        } catch (_: Exception) {
            null
        } finally {
            derivedKeyBytes?.fill(0)
        }
    }

    fun generateSalt(): String {
        val salt = ByteArray(16)
        secureRandom.nextBytes(salt)
        return Base64.encodeToString(salt, Base64.NO_WRAP)
    }

    private fun encryptWithKeyBytes(plainText: String, keyBytes: ByteArray): EncryptedPayload {
        require(keyBytes.size == AES_KEY_BYTES) { "Panjang kunci AES-256 mesti 32 bait." }
        val secretKey = SecretKeySpec(keyBytes, "AES")

        val iv = ByteArray(GCM_IV_LENGTH)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(AES_ALGORITHM)
        val spec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, spec)

        val encryptedBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        return EncryptedPayload(
            ciphertextBase64 = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP),
            ivBase64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        )
    }

    private fun decryptWithKeyBytes(
        ciphertextBase64: String,
        ivBase64: String,
        keyBytes: ByteArray
    ): String? {
        if (keyBytes.size != AES_KEY_BYTES) return null
        val iv = Base64.decode(ivBase64.trim(), Base64.DEFAULT)
        if (iv.size != GCM_IV_LENGTH) return null
        val cipherBytes = Base64.decode(ciphertextBase64.trim(), Base64.DEFAULT)
        if (cipherBytes.size < GCM_TAG_BYTES) return null

        val secretKey = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance(AES_ALGORITHM)
        val spec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)

        val decryptedBytes = cipher.doFinal(cipherBytes)
        return String(decryptedBytes, Charsets.UTF_8)
    }

    private fun deriveKeyBytesFromPin(pin: String, saltBase64: String): ByteArray {
        val salt = Base64.decode(saltBase64.trim(), Base64.DEFAULT)
        require(salt.size >= MIN_SALT_BYTES) { "Salt penyulitan tidak sah." }
        val pinChars = pin.toCharArray()
        val spec = PBEKeySpec(pinChars, salt, PBKDF2_ITERATIONS, KEY_SIZE)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val tmp: SecretKey = factory.generateSecret(spec)
            tmp.encoded
        } finally {
            spec.clearPassword()
            pinChars.fill('\u0000')
        }
    }
}
