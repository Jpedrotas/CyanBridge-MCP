package com.fersaiyan.cyanbridge.heycyan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import org.json.JSONObject

internal data class PhoneSnapshot(
    val connected: Boolean,
    val battery: Int?,
    val automatic: Boolean,
    val syncing: Boolean,
    val localCount: Int,
)

/** Only the explicit share UI calls this client. The glasses transport has no reference to it. */
internal class PhoneMcpClient(origin: String, private val token: String, fingerprint: String) {
    private val endpoint = URI(origin.trim()).apply {
        require(scheme == "https" && !host.isNullOrBlank() && userInfo == null &&
            rawQuery == null && rawFragment == null && rawPath in listOf("", "/") &&
            (port == -1 || port in 1..65535))
    }
    private val expected = fingerprint.replace(":", "").trim().also {
        require(Regex("[0-9a-fA-F]{64}").matches(it))
        require(Regex("[A-Za-z0-9_-]{43,128}").matches(token))
    }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val tls = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<X509TrustManager>(object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificate validation is not supported")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                val certificate = chain?.firstOrNull() ?: throw CertificateException("Missing server certificate")
                certificate.checkValidity()
                val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                if (!MessageDigest.isEqual(actual, expected)) throw CertificateException("Unexpected certificate")
            }
        }), SecureRandom())
    }

    fun share(file: File) {
        if (file.extension.equals("heic", ignoreCase = true)) {
            shareHeicAsJpeg(file)
            return
        }
        val mime = when (file.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            else -> throw IOException("unsupported_media")
        }
        val length = file.length()
        val limit = if (mime == "image/jpeg" || mime == "image/png") 5 else 16
        if (length !in 1..limit * 1024L * 1024L) throw IOException("size")
        send("/ingest/media", mime, length, expectedStatus = 201, importedAt = file.lastModified()) {
            file.inputStream().use { input -> input.copyTo(it) }
        }
    }

    private fun shareHeicAsJpeg(file: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("unsupported_image")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight).toLong() > 2048L * sample) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("unsupported_image")
        val output = ByteArrayOutputStream()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) throw IOException("unsupported_image")
        } finally {
            bitmap.recycle()
        }
        val size = output.size()
        if (size !in 1..5 * 1024 * 1024) throw IOException("size")
        send("/ingest/media", "image/jpeg", size.toLong(), expectedStatus = 201, importedAt = file.lastModified()) {
            output.writeTo(it)
        }
    }

    fun status(snapshot: PhoneSnapshot) {
        val bytes = JSONObject().put("connected", snapshot.connected)
            .put("battery", snapshot.battery ?: JSONObject.NULL)
            .put("automatic", snapshot.automatic).put("syncing", snapshot.syncing)
            .put("local_count", snapshot.localCount).toString().toByteArray()
        send("/ingest/status", "application/json", bytes.size.toLong(), expectedStatus = 204) { it.write(bytes) }
    }

    private fun send(
        route: String,
        mime: String,
        length: Long,
        expectedStatus: Int,
        importedAt: Long? = null,
        write: (java.io.OutputStream) -> Unit,
    ) {
        val connection = endpoint.resolve(route).toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            connection.sslSocketFactory = tls.socketFactory
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 10_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(length)
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", mime)
            importedAt?.let { connection.setRequestProperty("X-CyanBridge-Imported-Ms", it.toString()) }
            connection.outputStream.use(write)
            if (connection.responseCode != expectedStatus) throw IOException("share_refused")
        } finally {
            connection.disconnect()
        }
    }
}
