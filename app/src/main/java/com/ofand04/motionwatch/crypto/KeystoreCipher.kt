package com.ofand04.motionwatch.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM encryption backed by a non-exportable Android Keystore key. */
class KeystoreCipher {
    fun encryptBytes(alias: String, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias))
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain)
        return iv + encrypted
    }

    fun decryptBytes(alias: String, encryptedWithIv: ByteArray): ByteArray {
        require(encryptedWithIv.size > IV_LENGTH + TAG_LENGTH_BYTES) { "Encrypted data is truncated" }
        val iv = encryptedWithIv.copyOfRange(0, IV_LENGTH)
        val encrypted = encryptedWithIv.copyOfRange(IV_LENGTH, encryptedWithIv.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(TAG_LENGTH_BITS, iv))
        return cipher.doFinal(encrypted)
    }

    fun encryptFile(alias: String, source: File, destination: File, magic: ByteArray) {
        destination.parentFile?.mkdirs()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias))
        FileOutputStream(destination).use { fileOutput ->
            BufferedOutputStream(fileOutput).use { buffered ->
                buffered.write(magic)
                buffered.write(cipher.iv)
                CipherOutputStream(buffered, cipher).use { encryptedOutput ->
                    FileInputStream(source).use { input -> input.copyTo(encryptedOutput, BUFFER_SIZE) }
                }
            }
        }
    }

    fun decryptFile(alias: String, source: File, destination: File, expectedMagic: ByteArray) {
        destination.parentFile?.mkdirs()
        DataInputStream(BufferedInputStream(FileInputStream(source))).use { input ->
            val magic = ByteArray(expectedMagic.size)
            input.readFully(magic)
            require(magic.contentEquals(expectedMagic)) { "Unrecognized encrypted file" }
            val iv = ByteArray(IV_LENGTH)
            input.readFully(iv)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            CipherInputStream(input, cipher).use { encryptedInput ->
                FileOutputStream(destination).use { output ->
                    encryptedInput.copyTo(output, BUFFER_SIZE)
                    output.fd.sync()
                }
            }
        }
    }

    private fun key(alias: String): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        const val IV_LENGTH = 12
        private const val TAG_LENGTH_BITS = 128
        private const val TAG_LENGTH_BYTES = 16
        private const val BUFFER_SIZE = 64 * 1024
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}
