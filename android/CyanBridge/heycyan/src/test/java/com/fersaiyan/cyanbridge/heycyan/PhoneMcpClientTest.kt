package com.fersaiyan.cyanbridge.heycyan

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneMcpClientTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun sendsSelectedBytesOnlyForMatchingTlsPinAndHost() {
        val keyFile = File(temp.root, "test-keys.p12")
        val password = "test-key-password"
        val javaBin = File(System.getProperty("java.home"), "bin")
        val keytool = File(javaBin, if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "keytool.exe" else "keytool")
        val process = ProcessBuilder(
            keytool.absolutePath, "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048",
            "-storetype", "PKCS12", "-keystore", keyFile.absolutePath, "-storepass", password,
            "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "1",
        ).redirectErrorStream(true).start()
        val keytoolOutput = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(keytoolOutput, 0, process.waitFor())
        val keys = KeyStore.getInstance("PKCS12").apply {
            keyFile.inputStream().use { load(it, password.toCharArray()) }
        }
        val cert = keys.getCertificate("server")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keys, password.toCharArray())
        }
        val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        val server = tls.serverSocketFactory.createServerSocket()
        server.bind(InetSocketAddress("127.0.0.1", 0))
        val requests = AtomicInteger()
        val body = AtomicReference<ByteArray>()
        val auth = AtomicReference<String>()
        val executor = Executors.newCachedThreadPool()
        val completed = java.util.concurrent.CountDownLatch(1)
        executor.submit {
            while (!server.isClosed) {
                val socket = try {
                    server.accept() as SSLSocket
                } catch (_: java.net.SocketException) {
                    break
                }
                executor.submit {
                    try {
                        socket.use {
                            socket.soTimeout = 2_500
                            val input = socket.inputStream.buffered()
                            assertEquals("POST /ingest/media HTTP/1.1", input.line())
                            val headers = generateSequence { input.line().takeIf(String::isNotEmpty) }
                                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                            auth.set(headers["authorization"])
                            body.set(input.readNBytes(checkNotNull(headers["content-length"]).toInt()))
                            socket.outputStream.write("HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            socket.outputStream.flush()
                            requests.incrementAndGet()
                            completed.countDown()
                        }
                    } catch (_: SSLException) {
                        // The client aborts before sending HTTP on a pin or hostname mismatch.
                    } catch (_: EOFException) {
                        // A hostname mismatch may close after completing the handshake.
                    } catch (_: SocketTimeoutException) {
                        // The client may leave an abandoned handshake open briefly.
                    }
                }
            }
        }
        try {
            val file = temp.newFile("example.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val token = "A".repeat(43)
            val port = server.localPort
            assertThrows(SSLException::class.java) {
                PhoneMcpClient("https://localhost:$port", token, "0".repeat(64)).share(file)
            }
            assertThrows(java.io.IOException::class.java) {
                PhoneMcpClient("https://127.0.0.1:$port", token, fingerprint).share(file)
            }
            assertEquals(0, requests.get())
            PhoneMcpClient("https://localhost:$port", token, fingerprint).share(file)
            assertTrue(completed.await(6, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, requests.get())
            assertEquals("Bearer $token", auth.get())
            assertArrayEquals(file.readBytes(), body.get())
            assertThrows(IllegalArgumentException::class.java) {
                PhoneMcpClient("http://localhost:$port", token, fingerprint)
            }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    private fun BufferedInputStream.line(): String {
        val output = StringBuilder()
        while (true) {
            when (val char = read()) {
                -1 -> throw EOFException()
                10 -> return output.toString()
                13 -> Unit
                else -> output.append(char.toChar())
            }
        }
    }

}
