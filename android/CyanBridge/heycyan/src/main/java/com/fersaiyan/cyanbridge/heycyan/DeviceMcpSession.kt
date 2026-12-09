package com.fersaiyan.cyanbridge.heycyan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class DeviceMcpSession(private val context: Context) {
    private val catalogue = DeviceMcpCatalogue(LocalMediaStore(File(context.noBackupFilesDir, "glasses-media")))
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var server: DeviceMcpServer? = null
    private var expiration: Job? = null
    @Volatile private var deadline = 0L
    val tunnel = AndroidTunnelSession(context, catalogue) { server != null && SystemClock.elapsedRealtime() < deadline }

    var mode by mutableStateOf(DeviceMcpMode.PRIVATE)
        private set
    var endpoint by mutableStateOf<String?>(null)
        private set
    var internet by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var token: String? = null
        private set

    fun start(value: DeviceMcpMode) {
        stop()
        if (value == DeviceMcpMode.PRIVATE) return
        try {
            val sessionToken = newToken()
            val expiresAt = SystemClock.elapsedRealtime() + 30 * 60_000
            val localServer = DeviceMcpServer(sessionToken, DeviceMcpProtocol(catalogue), unexpired = {
                SystemClock.elapsedRealtime() < expiresAt
            })
            deadline = expiresAt
            server = localServer
            catalogue.setMode(value)
            mode = value
            token = sessionToken
            endpoint = "http://127.0.0.1:${localServer.port}/mcp"
            message = "Sessão MCP local ativa durante 30 minutos."
            expiration = scope.launch {
                while (SystemClock.elapsedRealtime() < expiresAt) {
                    internet = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    delay(5_000)
                }
                stop()
            }
        } catch (_: Exception) {
            stop()
            message = "Não foi possível iniciar a sessão MCP local."
        }
    }

    fun snapshot(value: PhoneSnapshot) { catalogue.snapshot = value }

    fun committed(file: File) { runCatching { catalogue.approve(file, automatic = true) } }

    fun approve(file: File) {
        val added = runCatching { catalogue.approve(file) }.getOrDefault(false)
        message = if (added) "Ficheiro disponível na sessão MCP." else "Ficheiro indisponível ou acima do limite."
    }

    fun stop() {
        deadline = 0
        tunnel.disconnect()
        catalogue.setMode(DeviceMcpMode.PRIVATE)
        ChatGptPhotoProvider.revoke(context)
        runCatching { server?.close() }
        server = null
        expiration?.cancel()
        expiration = null
        token = null
        endpoint = null
        internet = false
        mode = DeviceMcpMode.PRIVATE
        message = ""
    }

    fun close() {
        stop()
        tunnel.close()
        scope.cancel()
    }

    private fun newToken(): String {
        val alias = "cyanbridge-device-mcp-hmac"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(alias, null) ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore",
        ).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
            generateKey()
        }
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
            Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(nonce),
        )
    }
}
