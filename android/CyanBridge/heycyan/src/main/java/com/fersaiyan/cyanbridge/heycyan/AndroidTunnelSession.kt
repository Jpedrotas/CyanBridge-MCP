package com.fersaiyan.cyanbridge.heycyan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.nativebridge.tunnelbridge.Client
import com.fersaiyan.cyanbridge.nativebridge.tunnelbridge.Tunnelbridge
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owned by the existing foreground service, independently of the activity. */
internal class AndroidTunnelSession(
    private val context: Context,
    private val catalogue: DeviceMcpCatalogue,
    private val capture: (String, kotlinx.serialization.json.JsonObject) -> kotlinx.serialization.json.JsonObject,
    private val sharing: () -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = TunnelCredentialStore(context)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var running: Job? = null
    private val sdkLock = Mutex()
    private var testing: Job? = null
    private var bridge: Client? = null
    private var listener: DeviceMcpServer? = null

    var configured by mutableStateOf(false)
        private set
    var active by mutableStateOf(false)
        private set
    var state by mutableStateOf("Desligado")
        private set
    var testResult by mutableStateOf("")
        private set
    var reconnects by mutableStateOf(0L)
        private set
    var mcpAvailable by mutableStateOf(false)
        private set

    init {
        scope.launch { configured = load() != null }
    }

    fun save(id: String, key: String) {
        disconnect()
        scope.launch {
            val credentials = TunnelCredentials(id.trim(), key.trim())
            if (!credentials.valid()) {
                state = "ID ou chave de execução inválidos. Não uses uma chave administrativa."
                return@launch
            }
            configured = withContext(Dispatchers.IO) { runCatching { store.save(credentials) }.isSuccess }
            state = if (configured) "Configuração guardada" else "Falha ao guardar no Keystore"
        }
    }

    fun forget() {
        disconnect()
        scope.launch {
            val deleted = withContext(Dispatchers.IO) { runCatching { store.delete() }.isSuccess }
            configured = load() != null
            state = if (deleted) "Configuração removida" else "Falha ao remover a configuração"
        }
    }

    fun connect(diagnostic: Boolean) {
        if (active || !sharing()) return
        if ("arm64-v8a" !in Build.SUPPORTED_ABIS) {
            state = "O cliente do túnel requer Android ARM64."
            return
        }
        active = true
        reconnects = 0
        state = "A preparar ligação"
        running = scope.launch {
            sdkLock.withLock {
                val usage = Usage()
                try {
                    val credentials = load()
                    if (credentials == null) {
                        state = "Configuração indisponível. Volta a guardar o ID e a chave."
                        return@withLock
                    }
                    val servedCatalogue = if (diagnostic) withContext(Dispatchers.IO) { diagnosticCatalogue() } else catalogue
                    val token = token()
                    val server = DeviceMcpServer(
                        token, DeviceMcpProtocol(
                            servedCatalogue, maxMediaBytes = 6 * 1024 * 1024,
                            capture = capture.takeUnless { diagnostic },
                            photoWidget = context.assets.open("mcp-photo.html").bufferedReader().use { it.readText() },
                        ),
                        unexpired = sharing, onResponse = ::recordResponse,
                    )
                    listener = server
                    mcpAvailable = true
                    var startedBefore = false
                    while (isActive && sharing()) {
                        val network = validatedDefault()
                        if (network == null) {
                            state = "À espera de uma rede com Internet validada"
                            delay(2_000)
                            continue
                        }
                        val client = withContext(Dispatchers.IO) {
                            Tunnelbridge.newClient(credentials.id, credentials.runtimeKey, server.port.toLong(), token)
                        }
                        bridge = client
                        if (startedBefore) reconnects++
                        startedBefore = true
                        val clean = runAttempt(client, network, diagnostic)
                        if (bridge === client) bridge = null
                        if (!clean) {
                            state = "Erro no cliente oficial. Nova tentativa em 10 segundos."
                            delay(10_000)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: LinkageError) {
                    state = "Não foi possível carregar o SDK ARM64."
                } catch (_: Exception) {
                    state = "Não foi possível iniciar o túnel. Verifica a configuração."
                } finally {
                    usage.log()
                    if (isActive) release()
                }
            }
        }
    }

    private suspend fun runAttempt(client: Client, network: Network, diagnostic: Boolean): Boolean = coroutineScope {
        val native = async(Dispatchers.IO) { runCatching { client.run() }.isSuccess }
        val started = SystemClock.elapsedRealtime()
        var sdkReconnects = 0L
        try {
            while (isActive && sharing() && !native.isCompleted && validatedDefault() == network) {
                val current = client.reconnects()
                reconnects += (current - sdkReconnects).coerceAtLeast(0)
                sdkReconnects = current
                state = when (client.status().toInt()) {
                    1 -> if (diagnostic) "Ligado · só imagem sintética" else "Ligado à OpenAI"
                    2 -> "Falha na consulta à OpenAI · SDK a tentar novamente"
                    4 -> "Credencial ou acesso ao túnel recusado pela OpenAI"
                    else -> if (SystemClock.elapsedRealtime() - started > 35_000)
                        "Sem resposta da OpenAI. Verifica a chave, as permissões e a rede." else "A ligar à OpenAI"
                }
                delay(1_000)
            }
            if (!native.isCompleted) {
                state = "Rede alterada · a restabelecer ligação"
                client.close()
            }
            native.await()
        } finally {
            client.close()
        }
    }

    fun test() {
        if (!sharing() || testing?.isActive == true) return
        testResult = "A testar o MCP local…"
        testing = scope.launch {
            testResult = try {
                val outcome = withContext(Dispatchers.IO) {
                    val started = SystemClock.elapsedRealtime()
                    val token = token()
                    DeviceMcpServer(token, DeviceMcpProtocol(diagnosticCatalogue()), unexpired = sharing).use { server ->
                        val bytes = Tunnelbridge.probe(server.port.toLong(), token)
                        val elapsed = SystemClock.elapsedRealtime() - started
                        Log.i(TAG, "diagnostic_ms=$elapsed image_bytes=$bytes")
                        "$bytes bytes sintéticos em $elapsed ms"
                    }
                }
                val online = if (bridge?.status()?.toInt() == 1) " · túnel ativo" else " · sem teste remoto"
                "MCP local OK · $outcome$online"
            } catch (error: CancellationException) {
                throw error
            } catch (_: LinkageError) {
                "SDK ARM64 indisponível."
            } catch (_: Exception) {
                "Falha no teste MCP local."
            }
        }
    }

    fun disconnect() {
        release()
        running?.cancel()
        running = null
        testing?.cancel()
        testing = null
        testResult = ""
        state = "Desligado"
    }

    private fun release() {
        runCatching { listener?.close() }
        listener = null
        bridge?.close()
        bridge = null
        active = false
        mcpAvailable = false
    }

    fun close() {
        disconnect()
        scope.cancel()
    }

    private suspend fun load(): TunnelCredentials? =
        withContext(Dispatchers.IO) { runCatching { store.read() }.getOrNull() }

    private fun validatedDefault(): Network? = connectivity.activeNetwork?.takeIf {
        connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun diagnosticCatalogue(): DeviceMcpCatalogue {
        val root = File(context.noBackupFilesDir, "mcp-diagnostic")
        val item = File(root, "fixture/image/cyanbridge-pixel-test.png")
        item.parentFile?.mkdirs()
        // AtomicFile makes simultaneous local and remote diagnostic setup safe.
        synchronized(diagnosticLock) {
            if (!item.isFile) {
                val atomic = android.util.AtomicFile(item)
                val output = atomic.startWrite()
                try {
                    context.assets.open(item.name).use { it.copyTo(output) }
                    atomic.finishWrite(output)
                } catch (error: Exception) {
                    atomic.failWrite(output)
                    throw error
                }
            }
        }
        return DeviceMcpCatalogue(LocalMediaStore(root)).apply {
            setMode(DeviceMcpMode.MANUAL)
            check(approve(item))
        }
    }

    private fun recordResponse(ms: Long, bytes: Int) {
        // Bucket sizes so logs cannot fingerprint an individual photo.
        val bucketKiB = ((bytes + 65_535) / 65_536) * 64
        Log.i(TAG, "mcp_response_ms=$ms response_bucket_kib=$bucketKiB")
    }

    private class Usage {
        private val elapsed = SystemClock.elapsedRealtime()
        private val cpu = Process.getElapsedCpuTime()
        private val rx = TrafficStats.getUidRxBytes(Process.myUid())
        private val tx = TrafficStats.getUidTxBytes(Process.myUid())

        fun log() {
            val rxNow = TrafficStats.getUidRxBytes(Process.myUid())
            val txNow = TrafficStats.getUidTxBytes(Process.myUid())
            val read = if (rx < 0 || rxNow < rx) -1 else rxNow - rx
            val written = if (tx < 0 || txNow < tx) -1 else txNow - tx
            Log.i(TAG, "session_ms=${SystemClock.elapsedRealtime() - elapsed} app_cpu_ms=${Process.getElapsedCpuTime() - cpu} app_pss_kib=${Debug.getPss()} uid_rx_bytes=$read uid_tx_bytes=$written")
        }
    }

    companion object {
        private const val TAG = "CyanBridgeTunnel"
        private val diagnosticLock = Any()

        private fun token(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(32).also { SecureRandom().nextBytes(it) },
        )
    }
}
