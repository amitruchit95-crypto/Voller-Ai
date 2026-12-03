package com.example.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM encrypted local vault for uploaded files
 * (documents, images, reels) and sensitive offline cache data.
 */
class EncryptedVault(context: Context) {

    private val vaultDir: File = File(context.applicationContext.filesDir, "encrypted_vault").apply {
        if (!exists()) mkdirs()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingKey = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existingKey != null) {
            return existingKey.secretKey
        }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    suspend fun saveEncrypted(plainBytes: ByteArray, prefix: String = "item"): String =
        withContext(Dispatchers.IO) {
            val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "").take(24).ifBlank { "item" }
            val keyName = "${safePrefix}_${UUID.randomUUID().toString().replace("-", "").take(16)}.enc"
            val targetFile = File(vaultDir, keyName)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val cipherText = cipher.doFinal(plainBytes)

            // File format: [1 byte ivLength][iv bytes][ciphertext + GCM auth tag]
            targetFile.outputStream().use { out ->
                out.write(iv.size)
                out.write(iv)
                out.write(cipherText)
            }
            keyName
        }

    suspend fun readDecrypted(vaultKey: String): ByteArray? = withContext(Dispatchers.IO) {
        if (vaultKey.contains("..") || vaultKey.contains("/") || vaultKey.contains("\\")) {
            return@withContext null
        }
        val file = File(vaultDir, vaultKey)
        if (!file.exists()) return@withContext null
        try {
            val allBytes = file.readBytes()
            if (allBytes.size < 14) return@withContext null
            val ivLength = allBytes[0].toInt() and 0xFF
            if (ivLength <= 0 || allBytes.size <= 1 + ivLength) return@withContext null
            val iv = allBytes.copyOfRange(1, 1 + ivLength)
            val cipherText = allBytes.copyOfRange(1 + ivLength, allBytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(cipherText)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt vault file: $vaultKey", e)
            null
        }
    }

    suspend fun deleteEncrypted(vaultKey: String?) = withContext(Dispatchers.IO) {
        if (vaultKey.isNullOrBlank() || vaultKey.contains("..") || vaultKey.contains("/")) return@withContext
        val file = File(vaultDir, vaultKey)
        if (file.exists()) {
            file.delete()
        }
    }

    suspend fun clearAll(): Int = withContext(Dispatchers.IO) {
        val files = vaultDir.listFiles() ?: return@withContext 0
        var removed = 0
        for (file in files) {
            if (file.delete()) removed++
        }
        removed
    }

    suspend fun totalEncryptedBytes(): Long = withContext(Dispatchers.IO) {
        vaultDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    private companion object {
        const val TAG = "EncryptedVault"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "voller_ai_local_vault_aes256_gcm"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}
