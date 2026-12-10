package com.fersaiyan.cyanbridge.heycyan

import java.io.File
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceMcpTest {
    @get:Rule val temp = TemporaryFolder()

    private fun photo(root: File): File {
        val folder = File(root, "device/item").apply { mkdirs() }
        val file = File(folder, "test.png")
        checkNotNull(javaClass.getResourceAsStream("/cyanbridge-pixel-test.png")).use { source ->
            file.outputStream().use { source.copyTo(it) }
        }
        return file
    }

    @Test
    fun modesOnlyExposeExplicitlyApprovedFilesAndNewPhotos() {
        val root = temp.newFolder()
        val catalogue = DeviceMcpCatalogue(LocalMediaStore(root))
        val image = photo(root)
        val audio = File(image.parentFile, "voice.opus").apply { writeText("test") }
        val outside = temp.newFile("outside.png").apply { writeText("private") }
        assertFalse(catalogue.approve(image))
        catalogue.setMode(DeviceMcpMode.MANUAL)
        assertFalse(catalogue.approve(image, automatic = true))
        assertFalse(catalogue.approve(outside))
        assertTrue(catalogue.approve(image))
        assertTrue(catalogue.approve(audio))
        assertEquals(2, catalogue.list(10, null, null)["items"]?.jsonArray?.size)
        catalogue.setMode(DeviceMcpMode.ASSISTED)
        assertEquals(0, catalogue.list(10, null, null)["items"]?.jsonArray?.size)
        assertFalse(catalogue.approve(audio, automatic = true))
        assertTrue(catalogue.approve(image, automatic = true))
        assertArrayEquals(image.readBytes(), Base64.getDecoder().decode(catalogue.content(null)["data"]?.jsonPrimitive?.content))
        catalogue.setMode(DeviceMcpMode.PRIVATE)
        assertThrows(IllegalStateException::class.java) { catalogue.content(null) }
    }

    @Test
    fun authenticatedLoopbackServesSixToolsAndExactImageBytes() {
        val root = temp.newFolder()
        val image = photo(root)
        val catalogue = DeviceMcpCatalogue(LocalMediaStore(root))
        catalogue.setMode(DeviceMcpMode.MANUAL)
        catalogue.snapshot = PhoneSnapshot(true, 64, true, false, 1)
        assertTrue(catalogue.approve(image))
        val allowed = AtomicBoolean(true)
        DeviceMcpServer("test-token", DeviceMcpProtocol(catalogue), allowed::get).use { server ->
            assertEquals(401, call(server.port, "ping", token = "incorrect").first)
            assertEquals(403, call(server.port, "ping", origin = "https://example.invalid").first)
            assertEquals(202, call(server.port, "notifications/initialized", notification = true).first)
            assertEquals("2025-11-25", call(server.port, "initialize").second?.get("protocolVersion")?.jsonPrimitive?.content)
            val tools = call(server.port, "tools/list").second?.get("tools")?.jsonArray
                ?.map { it.jsonObject["name"]?.jsonPrimitive?.content }?.toSet()
            assertEquals(setOf("get_status", "get_battery", "list_media", "get_latest_photo", "get_media", "get_sync_status"), tools)
            val started = System.nanoTime()
            val photo = call(server.port, "tools/call", """{"name":"get_latest_photo"}""")
            val elapsed = (System.nanoTime() - started) / 1_000_000.0
            val content = photo.second?.get("content")?.jsonArray?.single()?.jsonObject
            assertEquals("image/png", content?.get("mimeType")?.jsonPrimitive?.content)
            assertArrayEquals(image.readBytes(), Base64.getDecoder().decode(content?.get("data")?.jsonPrimitive?.content))
            println("Pixel MCP loopback fixture: ${image.length()} bytes, $elapsed ms")
            val invalid = call(server.port, "tools/call", """{"name":"get_media","arguments":{"media_id":"../test.png"}}""")
            assertEquals(-32602, invalid.second?.get("code")?.jsonPrimitive?.int)
            allowed.set(false)
            assertEquals(401, call(server.port, "ping").first)
        }
    }

    private fun call(port: Int, method: String, params: String = "{}", token: String = "test-token",
                     origin: String? = null, notification: Boolean = false): Pair<Int, JsonObject?> {
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            val id = if (notification) "" else "\"id\":1,"
            val body = """{"jsonrpc":"2.0",$id"method":"$method","params":$params}""".toByteArray()
            val output = socket.getOutputStream()
            output.write(buildString {
                append("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\n")
                if (origin != null) append("Origin: $origin\r\n")
                append("Content-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n")
            }.toByteArray())
            output.write(body)
            output.flush()
            val input = socket.getInputStream().bufferedReader()
            val status = input.readLine().split(' ')[1].toInt()
            while (input.readLine()?.isNotEmpty() == true) { /* response headers */ }
            if (status != 200) return@use status to null
            val message = Json.parseToJsonElement(input.readText()).jsonObject
            status to (message["result"] ?: message["error"])?.jsonObject
        }
    }
}
