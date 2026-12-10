package com.fersaiyan.cyanbridge.heycyan

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaImportTest {
    @get:Rule val temp = TemporaryFolder()

    private val photo = item("IMG_001.jpg")
    private val video = item("VID_001.mp4")
    private val audio = item("REC_001.opus")
    private fun item(name: String) = requireNotNull(RemoteMedia.parse("/files/$name", "/files/"))

    @Test
    fun importsThreeKindsAndSkipsExistingItemsAfterRestart() = runBlocking {
        val root = temp.newFolder()
        val source = FakeGlasses(listOf(video, audio, photo, photo))
        val store = LocalMediaStore(root)
        assertEquals(3, store.reconcile("device-a", source))
        assertEquals(listOf(photo, video, audio), source.opens)
        assertEquals(0, LocalMediaStore(root).reconcile("device-a", source))
        assertEquals(3, source.opens.size)
        assertEquals(3, LocalMediaStore(root).reconcile("device-b", source))
        assertEquals(6, store.entries().map { it.name }.size)
    }

    @Test
    fun incompleteFileIsNeverPublishedAndNextRunRetriesOnlyMissingFile() = runBlocking {
        val root = temp.newFolder()
        val interrupted = FakeGlasses(listOf(photo, video), truncated = video)
        val store = LocalMediaStore(root)
        try {
            store.reconcile("device", interrupted)
            fail("Expected an incomplete transfer")
        } catch (_: IOException) {
            assertEquals(listOf(photo.name), store.entries().map { it.name })
            assertFalse(root.walkTopDown().any { it.name == ".partial" })
        }
        val retry = FakeGlasses(listOf(photo, video))
        assertEquals(1, LocalMediaStore(root).reconcile("device", retry))
        assertEquals(listOf(video), retry.opens)
        assertEquals(setOf(photo.name, video.name), store.entries().map { it.name }.toSet())
    }

    @Test
    fun simulatedCaptureIsPublishedOnlyAfterFullBytesAreCommitted() = runBlocking {
        val bytes = ByteArray(2 * 1024 * 1024) { 0x5a }
        val store = LocalMediaStore(temp.newFolder())
        val captureAt = System.nanoTime()
        val fakeGlasses = FakeGlasses(listOf(photo), bytes = bytes)
        assertEquals(1, store.reconcile("device", fakeGlasses, progress = { _, _, _ ->
            assertTrue(store.entries().map { it.name }.isEmpty())
        }))
        assertEquals(listOf(photo.name), store.entries().map { it.name })
        println("Simulated capture to local catalogue (2 MiB): ${(System.nanoTime() - captureAt) / 1_000_000.0} ms")
    }

    @Test
    fun acceptsOnlyLocalNumericEndpointsAndSafeMediaPaths() {
        for (ip in listOf("127.0.0.1", "8.8.8.8", "192.168.01.2", "169.254.1.1", "heycyan.example")) {
            assertThrows(IllegalArgumentException::class.java) { LocalMediaEndpoint.url(ip, "/files/media.config") }
        }
        for (path in listOf("/files/../photo.jpg", "/files/%2e%2e/photo.jpg", "/files/a.jpg?upload=1", "//outside/a.jpg")) {
            assertThrows(IllegalArgumentException::class.java) { LocalMediaEndpoint.url("192.168.4.1", path) }
        }
        assertEquals(
            "http://192.168.4.1:80/files/photo%201.jpg",
            LocalMediaEndpoint.url("192.168.4.1", "/files/photo 1.jpg").toString(),
        )
    }

    @Test
    fun readsBothGlassesIndexesAndRejectsRedirects() {
        val direct = HotspotMediaSource("192.168.4.1") {
            FakeHttp(200, "IMG_001.jpg\n../../private.jpg\nVID_001.mp4\nREC_001.opus")
        }
        assertEquals(listOf(photo, video, audio), direct.list())

        val aqc = HotspotMediaSource("192.168.4.1") { path ->
            if (path == "/files/media.config") FakeHttp(404)
            else FakeHttp(200, """{"file_list":[{"f":"storage/sd0/C/DCIM/1/a.jpg"}]}""")
        }
        assertEquals("/storage/sd0/C/DCIM/1/a.jpg", aqc.list().single().path)
        val redirect = FakeHttp(302)
        assertThrows(IOException::class.java) { HotspotMediaSource("192.168.4.1") { redirect }.list() }
        assertFalse(redirect.instanceFollowRedirects)
        assertTrue(redirect.closed)
    }

    @Test
    fun reportsBothIndexStatusesAndSuppressesExceptionMessages() {
        val missing = HotspotMediaSource("192.168.4.1") { path ->
            FakeHttp(if (path == "/files/media.config") 500 else 404)
        }
        val indexError = assertThrows(SyncFailure::class.java) { missing.list() }
        assertEquals("Índice HTTP", indexError.stage)
        assertTrue(indexError.detail.contains("/files/media.config HTTP 500"))
        assertTrue(indexError.detail.contains("vf_list.txt HTTP 404"))

        val stopped = HotspotMediaSource("192.168.4.1") {
            throw java.net.ConnectException("sample private data")
        }
        val httpError = assertThrows(SyncFailure::class.java) { stopped.list() }
        assertEquals("HTTP :80 /files/media.config", httpError.stage)
        assertEquals("ConnectException", httpError.detail)
    }

    @Test
    fun requestsConnectionCloseAndDistinguishesTruncatedHeadersFromBody() {
        val missingHeaders = FakeHttp(200, headerError = java.io.EOFException())
        val headerError = assertThrows(SyncFailure::class.java) {
            HotspotMediaSource("192.168.4.1") { missingHeaders }.list()
        }
        assertEquals("Cabeçalhos HTTP :80 /files/media.config", headerError.stage)
        assertEquals("EOFException", headerError.detail)
        assertEquals("close", missingHeaders.getRequestProperty("Connection"))
        assertTrue(missingHeaders.closed)

        val truncated = FakeHttp(200, "IMG_001.jpg", declaredLength = 100)
        val bodyError = assertThrows(SyncFailure::class.java) {
            HotspotMediaSource("192.168.4.1") { truncated }.list()
        }
        assertEquals("Corpo HTTP :80 /files/media.config", bodyError.stage)
        assertEquals("EOFException", bodyError.detail)
        assertTrue(truncated.closed)
    }

    @Test
    fun reassemblesAndChecksCrcOfSplitTransferReply() {
        val frame = byteArrayOf(0xbc.toByte(), 0x41, 1, 0, 0xff.toByte(), 0x41, 3)
        val parser = HotspotAnnouncementFrames()
        assertNull(parser.accept(frame.copyOfRange(0, 4)))
        assertArrayEquals(byteArrayOf(3), parser.accept(frame.copyOfRange(4, frame.size)))
        frame[4] = 0
        assertNull(parser.accept(frame))
    }

    private class FakeGlasses(
        private val items: List<RemoteMedia>,
        private val truncated: RemoteMedia? = null,
        private val bytes: ByteArray = byteArrayOf(1, 2, 3),
    ) : GlassesMediaSource {
        val opens = mutableListOf<RemoteMedia>()
        override fun list() = items
        override fun open(item: RemoteMedia): MediaDownload {
            opens.add(item)
            val length = bytes.size.toLong() + if (item == truncated) 1 else 0
            return MediaDownload(ByteArrayInputStream(bytes), length)
        }
    }

    private class FakeHttp(
        private val status: Int,
        private val body: String = "",
        private val declaredLength: Long = -1,
        private val headerError: java.io.IOException? = null,
    ) :
        HttpURLConnection(URL("http://192.168.4.1/")) {
        var closed = false
        override fun getResponseCode(): Int {
            headerError?.let { throw it }
            return status
        }
        override fun getContentLengthLong() = declaredLength
        override fun getInputStream() = body.byteInputStream()
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun connect() = Unit
    }
}
