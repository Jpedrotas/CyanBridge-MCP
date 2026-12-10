package com.fersaiyan.cyanbridge.heycyan

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import android.os.SystemClock
import android.util.Log
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiInfo
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.EOFException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Proxy
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only the network returned for the selected glasses' exact Wi-Fi specifier can carry requests. */
@SuppressLint("MissingPermission")
internal class GlassesHotspot(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun vpnActive(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    suspend fun <T> use(
        credentials: AqcHotspotProtocol.HotspotCredentials,
        reportedIp: () -> String?,
        preferAqc: Boolean,
        onDetail: (String) -> Unit,
        block: suspend (GlassesMediaSource) -> T,
    ): T {
        val started = SystemClock.elapsedRealtime()
        val available = CompletableDeferred<Network>()
        val link = object : ConnectivityManager.NetworkCallback() {
            @Volatile var network: Network? = null
            @Volatile var blocked = false

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (this.network == network) this.blocked = blocked
            }

            override fun onAvailable(network: Network) {
                this.network = network
                available.complete(network)
            }

            override fun onUnavailable() {
                available.completeExceptionally(SyncFailure("Associação Wi-Fi", "Android não disponibilizou a rede"))
            }

            override fun onLost(network: Network) {
                if (this.network == network) this.network = null
            }
        }
        val request = syncStep("Pedido Wi-Fi") {
            val specifier = WifiNetworkSpecifier.Builder().setSsid(credentials.ssid)
                .setWpa2Passphrase(credentials.password).build()
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier).build()
        }
        syncStep("Pedido Wi-Fi") { connectivity.requestNetwork(request, link, 28_000) }
        try {
            val network = withTimeoutOrNull(30_000) { available.await() }
                ?: throw SyncFailure("Associação Wi-Fi", "tempo esgotado (30 s)")
            val associatedAt = SystemClock.elapsedRealtime()
            Log.i("CyanBridgeMedia", "wifi_association_ms=${associatedAt - started}")
            val frequency = (connectivity.getNetworkCapabilities(network)?.transportInfo as? WifiInfo)
                ?.frequency?.takeIf { it > 0 }?.let { " · ${it} MHz" }.orEmpty()
            fun checkLink() {
                if (link.network != network) throw SyncFailure("Ligação Wi-Fi", "rede perdida (onLost)")
                if (link.blocked) throw SyncFailure("Ligação Wi-Fi", "Android bloqueou o acesso à rede local (onBlockedStatusChanged)")
            }
            var last: HotspotRoute? = null
            val route = withTimeoutOrNull(6_000) {
                while (true) {
                    checkLink()
                    val current = HotspotRoute.read(connectivity.getLinkProperties(network), reportedIp())
                    last = current
                    if (current.peer != null) return@withTimeoutOrNull current
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } ?: throw SyncFailure("Endereçamento IPv4", last?.describe() ?: "sem LinkProperties")
            val peer = checkNotNull(route.peer)
            val readyAt = SystemClock.elapsedRealtime()
            val joined = associatedAt - started
            Log.i("CyanBridgeMedia", "wifi_addressing_ms=${readyAt - associatedAt}")
            onDetail("Wi-Fi associado em ${joined} ms$frequency · ${route.describe()}")
            delay(2_000)
            val source = HotspotMediaSource(peer, preferAqc) { path ->
                checkLink()
                network.openConnection(LocalMediaEndpoint.url(peer, path), Proxy.NO_PROXY) as HttpURLConnection
            }
            val httpStarted = SystemClock.elapsedRealtime()
            source.awaitIndex()
            Log.i("CyanBridgeMedia", "http_index_ms=${SystemClock.elapsedRealtime() - httpStarted}")
            onDetail("Wi-Fi associado em ${joined} ms$frequency · ${route.describe()} · índice ${source.indexPath} em ${SystemClock.elapsedRealtime() - httpStarted + 2_000} ms após endereçamento")
            return block(source)
        } finally {
            runCatching { connectivity.unregisterNetworkCallback(link) }
        }
    }
}

private data class HotspotRoute(
    val addresses: List<String>,
    val gateway: String?,
    val dhcp: String?,
    val ble: String?,
    val peer: String?,
) {
    fun describe() = "IPv4 ${addresses.joinToString().ifEmpty { "—" }} · gateway ${gateway ?: "—"} · " +
        "DHCP ${dhcp ?: "—"} · BLE IP ${ble ?: "—"} · HTTP ${peer?.let { "$it:80" } ?: "—"}"

    companion object {
        fun read(properties: LinkProperties?, reported: String?): HotspotRoute {
            val local = properties?.linkAddresses.orEmpty().filter { it.address is Inet4Address }
            val gateway = properties?.routes.orEmpty().firstNotNullOfOrNull {
                (it.gateway as? Inet4Address)?.hostAddress?.takeIf { _ -> it.isDefaultRoute }
            }
            val dhcp = properties?.dhcpServerAddress?.hostAddress
            val ble = reported?.takeIf(LocalMediaEndpoint::isPrivateIp)
            val peer = listOfNotNull(ble, gateway, dhcp).firstOrNull { candidate ->
                LocalMediaEndpoint.isPrivateIp(candidate) &&
                    local.none { it.address.hostAddress == candidate } &&
                    properties?.routes.orEmpty().any {
                        !it.hasGateway() && !it.isDefaultRoute &&
                            it.matches(java.net.InetAddress.getByName(candidate))
                    }
            }
            return HotspotRoute(
                local.map { "${it.address.hostAddress}/${it.prefixLength}" },
                gateway?.takeIf(LocalMediaEndpoint::isPrivateIp),
                dhcp?.takeIf(LocalMediaEndpoint::isPrivateIp),
                ble,
                peer,
            )
        }
    }
}

/** Diagnostics carry controlled labels, HTTP status and exception types, never exception messages. */
internal class SyncFailure(val stage: String, val detail: String, cause: Exception? = null) : IOException(stage, cause)

internal inline fun <T> syncStep(stage: String, block: () -> T): T = try {
    block()
} catch (error: kotlinx.coroutines.CancellationException) {
    throw error
} catch (error: SyncFailure) {
    throw error
} catch (error: Exception) {
    val types = generateSequence<Throwable>(error) { it.cause }.take(4)
        .map { it.javaClass.simpleName }.distinct().joinToString(" / ")
    throw SyncFailure(stage, types, error)
}

internal object LocalMediaEndpoint {
    fun isPrivateIp(ip: String): Boolean {
        val parts = ip.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 } || ip != parts.joinToString(".")) return false
        return when (parts[0]) {
            10 -> true
            172 -> parts[1] in 16..31
            192 -> parts[1] == 168
            else -> false
        }
    }

    fun url(ip: String, path: String): java.net.URL {
        require(isPrivateIp(ip))
        require(path == "/files/media.config" || path == AqcHotspotProtocol.FILE_LIST_PATH ||
            RemoteMedia.parse(path, "/files/") != null || RemoteMedia.parse(path, "/storage/sd0/C/DCIM/") != null)
        return URI("http", null, ip, 80, path, null, null).toURL()
    }
}

internal class HotspotMediaSource(
    private val ip: String,
    private val preferAqc: Boolean = false,
    private val openConnection: (String) -> HttpURLConnection,
) : GlassesMediaSource {
    private var readyIndex: List<RemoteMedia>? = null
    var indexPath: String? = null
        private set

    suspend fun awaitIndex() {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var attempts = 0
        while (true) {
            attempts++
            try {
                readyIndex = withContext(Dispatchers.IO) { readIndex() }
                return
            } catch (error: SyncFailure) {
                if (error.stage == "Ligação Wi-Fi" || SystemClock.elapsedRealtime() >= deadline ||
                    error.detail.contains("redirecionamento")) {
                    if (error.stage == "Ligação Wi-Fi") throw error
                    throw SyncFailure(error.stage, "${error.detail} · $attempts tentativa(s)", error)
                }
                val premature = generateSequence<Throwable>(error) { it.cause }.take(6).any { it is EOFException }
                val wait = if (premature || error.detail.contains("HTTP 500")) 6_000L else 2_000L
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= wait) throw SyncFailure(error.stage, "${error.detail} · $attempts tentativa(s)", error)
                delay(wait)
            }
        }
    }

    override fun list(): List<RemoteMedia> = readyIndex ?: readIndex()

    private fun readIndex(): List<RemoteMedia> {
        val plain = "/files/media.config"
        val aqc = AqcHotspotProtocol.FILE_LIST_PATH
        val paths = if (preferAqc) listOf(aqc, plain) else listOf(plain, aqc)
        val failures = mutableListOf<String>()
        for (path in paths) {
            val (code, body) = fetch(path)
            if (code != 200) {
                failures += "$path HTTP $code"
                continue
            }
            val text = checkNotNull(body).removePrefix("\uFEFF")
            val items = if (path == plain) {
                if (text.trimStart().startsWith("<") || text.trimStart().startsWith("{")) {
                    throw SyncFailure("Índice $path", "esperada uma lista de nomes em texto")
                }
                text.lineSequence().mapNotNull { RemoteMedia.parse("/files/${it.trim()}", "/files/") }.toList()
            } else {
                val entries = runCatching { AqcHotspotProtocol.parseFileList(text) }.getOrNull()
                    ?: throw SyncFailure("Índice $path", "JSON file_list inválido")
                entries.mapNotNull { RemoteMedia.parse("/" + it.trimStart('/'), "/storage/sd0/C/DCIM/") }
            }
            indexPath = path
            return items
        }
        throw SyncFailure("Índice HTTP", failures.joinToString(" · "))
    }

    private fun connect(path: String): HttpURLConnection {
        LocalMediaEndpoint.url(ip, path)
        return openConnection(path).apply {
            instanceFollowRedirects = false
            connectTimeout = 5_000
            readTimeout = 6_000
            setRequestProperty("Accept-Encoding", "identity")
            // Embedded HTTP firmware can close idle connections without advertising it.
            setRequestProperty("Connection", "close")
            useCaches = false
        }
    }

    private fun fetch(path: String): Pair<Int, String?> = syncStep("HTTP :80 $path") {
        val connection = connect(path)
        try {
            val code = syncStep("Cabeçalhos HTTP :80 $path") { connection.responseCode }
            if (code in 300..399) throw SyncFailure("HTTP :80 $path", "HTTP $code (redirecionamento bloqueado)")
            code to if (code == 200) syncStep("Corpo HTTP :80 $path") { readIndexBody(connection, path) } else null
        } finally {
            connection.disconnect()
        }
    }

    private fun readIndexBody(connection: HttpURLConnection, path: String): String =
        connection.inputStream.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (output.size() + count > 1_048_576) throw SyncFailure("Índice $path", "excede 1 MiB")
                output.write(buffer, 0, count)
            }
            val declared = connection.contentLengthLong
            if (declared >= 0 && output.size().toLong() < declared) throw EOFException()
            output.toByteArray().decodeToString()
        }

    override fun open(item: RemoteMedia): MediaDownload = syncStep("Transferência HTTP :80") {
        val connection = connect(item.path)
        try {
            val code = connection.responseCode
            if (code != 200) throw SyncFailure("Transferência HTTP :80", "HTTP $code")
            val length = connection.contentLengthLong
            if (length < 0 && !connection.getHeaderField("Transfer-Encoding").equals("chunked", ignoreCase = true)) {
                throw SyncFailure("Transferência HTTP :80", "sem Content-Length ou chunked")
            }
            val input = object : java.io.FilterInputStream(connection.inputStream) {
                override fun read(): Int = syncStep("Leitura do ficheiro por HTTP") { super.read() }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    syncStep("Leitura do ficheiro por HTTP") { super.read(bytes, offset, length) }
            }
            MediaDownload(input, length, connection::disconnect)
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        }
    }
}
