package com.fersaiyan.cyanbridge.heycyan

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Proxy
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** Only the network returned for the selected glasses' exact Wi-Fi specifier can carry requests. */
@SuppressLint("MissingPermission")
internal class GlassesHotspot(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    suspend fun <T> use(
        credentials: AqcHotspotProtocol.HotspotCredentials,
        reportedIp: () -> String?,
        block: suspend (GlassesMediaSource) -> T,
    ): T {
        val available = CompletableDeferred<Network>()
        val link = object : ConnectivityManager.NetworkCallback() {
            @Volatile var network: Network? = null

            override fun onAvailable(network: Network) {
                this.network = network
                available.complete(network)
            }

            override fun onUnavailable() {
                available.completeExceptionally(IOException("wifi_unavailable"))
            }

            override fun onLost(network: Network) {
                if (this.network == network) this.network = null
            }
        }
        val specifier = WifiNetworkSpecifier.Builder().setSsid(credentials.ssid)
            .setWpa2Passphrase(credentials.password).build()
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier).build()
        connectivity.requestNetwork(request, link, 28_000)
        try {
            val network = withTimeout(30_000) { available.await() }
            val peer = withTimeout(4_000) {
                var ip: String?
                do {
                    val properties = connectivity.getLinkProperties(network)
                    val gateways = properties?.routes.orEmpty()
                        .filter { it.isDefaultRoute }.mapNotNull { it.gateway as? Inet4Address }
                    val addresses = (gateways + listOfNotNull(properties?.dhcpServerAddress))
                        .mapNotNull { it.hostAddress }.filter(LocalMediaEndpoint::isPrivateIp)
                    ip = reportedIp()?.takeIf { it in addresses } ?: addresses.firstOrNull()
                    if (reportedIp() != null && reportedIp() !in addresses) ip = null
                    if (ip == null) delay(150)
                } while (ip == null)
                checkNotNull(ip)
            }
            delay(2_000) // The original importer allows the glasses HTTP server to settle.
            return block(HotspotMediaSource(peer) { path ->
                if (link.network != network) throw IOException("wifi_lost")
                val url = LocalMediaEndpoint.url(peer, path)
                network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
            })
        } finally {
            runCatching { connectivity.unregisterNetworkCallback(link) }
        }
    }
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
    private val openConnection: (String) -> HttpURLConnection,
) : GlassesMediaSource {
    override fun list(): List<RemoteMedia> {
        val index = fetch("/files/media.config")
        if (index != null) {
            return index.lineSequence().mapNotNull { RemoteMedia.parse("/files/${it.trim()}", "/files/") }.toList()
        }
        val aqc = fetch(AqcHotspotProtocol.FILE_LIST_PATH) ?: throw IOException("media_index")
        val paths = runCatching { AqcHotspotProtocol.parseFileList(aqc) }.getOrNull() ?: throw IOException("media_index")
        return paths.mapNotNull { RemoteMedia.parse("/" + it.trimStart('/'), "/storage/sd0/C/DCIM/") }
    }

    private fun connect(path: String): HttpURLConnection {
        LocalMediaEndpoint.url(ip, path)
        return openConnection(path).apply {
            instanceFollowRedirects = false
            connectTimeout = 5_000
            readTimeout = 6_000
            setRequestProperty("Accept-Encoding", "identity")
            useCaches = false
        }
    }

    private fun fetch(path: String): String? {
        val connection = connect(path)
        try {
            if (connection.responseCode in 300..399) throw IOException("redirect")
            if (connection.responseCode != 200) return null
            return connection.inputStream.use {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 1_048_576) throw IOException("media_index_size")
                    output.write(buffer, 0, count)
                }
                output.toByteArray().decodeToString()
            }
        } finally {
            connection.disconnect()
        }
    }

    override fun open(item: RemoteMedia): MediaDownload {
        val connection = connect(item.path)
        try {
            if (connection.responseCode != 200) throw IOException("file_http")
            val length = connection.contentLengthLong
            if (length < 0 && !connection.getHeaderField("Transfer-Encoding").equals("chunked", ignoreCase = true)) {
                throw IOException("unframed_file")
            }
            return MediaDownload(connection.inputStream, length, connection::disconnect)
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        }
    }
}
