package com.fersaiyan.cyanbridge.heycyan

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class TunnelCredentials(val id: String, val runtimeKey: String) {
    fun valid(): Boolean = Regex("tunnel_([a-z0-9]{4}_)?[a-z0-9]{32}").matches(id) &&
        runtimeKey.startsWith("sk-") && !runtimeKey.startsWith("sk-admin") &&
        runtimeKey.length in 12..512 && runtimeKey.all { it in '!'..'~' }
}

internal class TunnelCredentialStore(context: Context) {
    private val storage = AtomicFile(File(context.noBackupFilesDir, "openai-tunnel.gcm"))
    private val alias = "cyanbridge-openai-tunnel-aes"

    @Synchronized
    fun save(credentials: TunnelCredentials) {
        require(credentials.valid())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val payload = cipher.doFinal((credentials.id + "\n" + credentials.runtimeKey).toByteArray())
        val output = storage.startWrite()
        try {
            check(cipher.iv.size == 12)
            output.write(cipher.iv)
            output.write(payload)
            storage.finishWrite(output)
        } catch (error: Exception) {
            storage.failWrite(output)
            throw error
        }
    }

    @Synchronized
    fun read(): TunnelCredentials? {
        if (!storage.baseFile.exists()) return null
        val bytes = storage.readFully()
        require(bytes.size in 29..700)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        }
        val (id, runtime) = cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString().split('\n', limit = 2)
        return TunnelCredentials(id, runtime).also { require(it.valid()) }
    }

    @Synchronized
    fun delete() {
        storage.delete()
        keystore().deleteEntry(alias)
    }

    private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(): SecretKey = keystore().getKey(alias, null) as? SecretKey
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
}
