package com.fersaiyan.cyanbridge.heycyan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.withContext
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

internal class DeviceMcpSession(private val context: Context, private val capture: RemoteCapture) {
    private val catalogue = DeviceMcpCatalogue(LocalMediaStore(File(context.noBackupFilesDir, "glasses-media")))
    private val settings = PermanentSharing(context)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var server: DeviceMcpServer? = null
    private var expiration: Job? = null
    @Volatile private var deadline = 0L
    val tunnel = AndroidTunnelSession(context, catalogue, ::captureTool) { sharing() }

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

    fun enablePermanent(startAtBoot: Boolean) {
        if (!settings.enable(startAtBoot)) {
            message = "Não foi possível guardar a autorização permanente."
            return
        }
        start(DeviceMcpMode.PERMANENT)
    }

    fun restorePermanent(): Boolean {
        if (!settings.enabled) return false
        if (mode == DeviceMcpMode.PERMANENT) return true
        start(DeviceMcpMode.PERMANENT)
        return mode == DeviceMcpMode.PERMANENT
    }

    fun connectTunnel(diagnostic: Boolean) {
        if (mode == DeviceMcpMode.PERMANENT && !settings.rememberTunnel(!diagnostic)) {
            message = "Não foi possível guardar a opção do túnel."
            return
        }
        tunnel.connect(diagnostic)
    }

    fun disarmTunnel() {
        settings.rememberTunnel(false)
        tunnel.disconnect()
    }

    fun start(value: DeviceMcpMode) {
        reset()
        if (value == DeviceMcpMode.PRIVATE) return
        try {
            val sessionToken = newToken()
            val expiresAt = if (value == DeviceMcpMode.PERMANENT) Long.MAX_VALUE
                else SystemClock.elapsedRealtime() + 30 * 60_000
            val localServer = DeviceMcpServer(sessionToken, DeviceMcpProtocol(catalogue, capture = ::captureTool), unexpired = {
                sharing()
            })
            deadline = expiresAt
            server = localServer
            catalogue.setMode(value)
            mode = value
            token = sessionToken
            endpoint = "http://127.0.0.1:${localServer.port}/mcp"
            message = if (value == DeviceMcpMode.PERMANENT) "Autorização permanente ativa."
                else "Sessão MCP local ativa durante 30 minutos."
            expiration = scope.launch {
                if (value == DeviceMcpMode.PERMANENT) {
                    val files = withContext(Dispatchers.IO) { catalogue.findPreviouslyApproved(settings.approvals()) }
                    if (server !== localServer) return@launch
                    files.forEach { catalogue.approve(it) }
                    refreshAuthorizations()
                    if (settings.tunnel) tunnel.connect(diagnostic = false)
                }
                while (SystemClock.elapsedRealtime() < expiresAt) {
                    internet = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    delay(5_000)
                }
                reset()
                message = "Sessão expirada. Inicia uma nova sessão para voltar a partilhar."
            }
        } catch (_: Exception) {
            reset()
            message = "Não foi possível iniciar a sessão MCP local."
        }
    }

    private fun sharing() = server != null && SystemClock.elapsedRealtime() < deadline

    private fun captureTool(name: String, args: JsonObject): JsonObject = runBlocking(Dispatchers.Main.immediate) {
        if (sharing()) capture.invoke(name, args)
        else buildJsonObject { put("status", "session_expired") }
    }

    fun snapshot(value: PhoneSnapshot) { catalogue.snapshot = value }

    var authorizationStatus by mutableStateOf("Nenhum ficheiro autorizado.")
        private set

    private fun refreshAuthorizations() {
        val count = catalogue.approvedIds().size
        authorizationStatus = if (count == 0) "Nenhum ficheiro autorizado."
            else "$count ficheiros autorizados nesta sessão."
    }

    fun authorizeVoiceRecording(id: String) {
        if (!sharing()) return
        val file = catalogue.findPreviouslyApproved(setOf(id)).singleOrNull() ?: return
        if (DeviceMcpCatalogue.mediaMime(file)?.substringBefore('/') in setOf("video", "audio")) {
            approveInternal(file, automatic = false)
        }
    }

    fun committed(file: File) { approveInternal(file, automatic = true) }

    fun approve(file: File) {
        message = if (approveInternal(file, automatic = false)) "Ficheiro disponível na sessão MCP."
            else "Ficheiro indisponível, fora da autorização ou acima do limite."
    }

    private fun approveInternal(file: File, automatic: Boolean): Boolean {
        if (server == null || SystemClock.elapsedRealtime() >= deadline) return false
        val started = SystemClock.elapsedRealtime()
        val added = runCatching { catalogue.approve(file, automatic) }.getOrDefault(false)
        if (!added) return false
        if (mode == DeviceMcpMode.PERMANENT &&
            !settings.rememberApprovals(settings.approvals() + catalogue.approvedIds())) {
            message = "O ficheiro está disponível, mas não foi possível guardar a autorização."
        }
        refreshAuthorizations()
        Log.i("CyanBridgeMedia", "catalogue_available_ms=${SystemClock.elapsedRealtime() - started}")
        return true
    }

    fun stop() {
        reset()
        if (!settings.disable()) message = "Partilha interrompida. Falha ao guardar a revogação."
    }

    private fun reset() {
        deadline = 0
        capture.allow(false)
        tunnel.disconnect()
        catalogue.setMode(DeviceMcpMode.PRIVATE)
        refreshAuthorizations()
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
        reset()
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
