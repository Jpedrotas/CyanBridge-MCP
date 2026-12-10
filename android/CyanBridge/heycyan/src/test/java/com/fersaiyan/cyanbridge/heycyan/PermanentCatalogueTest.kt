package com.fersaiyan.cyanbridge.heycyan

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PermanentCatalogueTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun restoresOnlyApprovedPhotosAndUsesCaptureOrderAcrossRestarts() {
        val root = temp.newFolder()
        val store = LocalMediaStore(root)
        val newer = file(root, "first", "20261210100100000.jpg", "new", 10_000)
        val older = file(root, "second", "20261210100000000.jpg", "old", 20_000)
        val privatePhoto = file(root, "third", "20261210100200000.jpg", "private", 30_000)
        val original = DeviceMcpCatalogue(store)
        original.setMode(DeviceMcpMode.PERMANENT)
        assertTrue(original.approve(newer, automatic = true))
        assertTrue(original.approve(older, automatic = true))
        val approved = original.approvedIds()

        val restored = DeviceMcpCatalogue(store)
        restored.setMode(DeviceMcpMode.PERMANENT)
        restored.findPreviouslyApproved(approved).forEach { assertTrue(restored.approve(it)) }
        val listing = restored.list(1, "image", null)
        val first = listing.getValue("items").jsonArray.single().jsonObject
        val id = first.getValue("id").jsonPrimitive.content
        assertEquals(id, listing.getValue("next_cursor").jsonPrimitive.content)
        assertEquals(1, restored.list(1, "image", id).getValue("items").jsonArray.size)
        val latest = restored.content(null).getValue("data").jsonPrimitive.content
        assertEquals("new", Base64.getDecoder().decode(latest).decodeToString())
        assertFalse(restored.findPreviouslyApproved(approved).contains(privatePhoto))
        older.setLastModified(40_000)
        assertFalse(restored.findPreviouslyApproved(approved).contains(older))
        restored.setMode(DeviceMcpMode.PRIVATE)
        assertThrows(IllegalStateException::class.java) { restored.content(id) }
    }

    @Test
    fun exposesOptInPhotoWidgetWithoutChangingImageContent() {
        val root = temp.newFolder()
        val catalogue = DeviceMcpCatalogue(LocalMediaStore(root))
        catalogue.setMode(DeviceMcpMode.MANUAL)
        assertTrue(catalogue.approve(file(root, "entry", "photo.jpg", "fixture", 20_000)))
        val protocol = DeviceMcpProtocol(catalogue, photoWidget = "<html>fixture</html>")
        fun result(method: String, params: String = "{}") = protocol.handle(
            """{"jsonrpc":"2.0","id":9,"method":"$method","params":$params}""",
        )!!.getValue("result").jsonObject
        val widget = result("tools/list").getValue("tools").jsonArray.single {
            it.jsonObject["name"] == JsonPrimitive("show_photo")
        }.jsonObject
        val uri = widget.getValue("_meta").jsonObject.getValue("ui").jsonObject.getValue("resourceUri")
        val resource = result("resources/read", """{"uri":$uri}""").getValue("contents").jsonArray.single().jsonObject
        assertEquals("text/html;profile=mcp-app", resource.getValue("mimeType").jsonPrimitive.content)
        val view = result("tools/call", """{"name":"show_photo"}""")
        val normal = result("tools/call", """{"name":"get_latest_photo"}""")
        assertEquals(normal.getValue("content"), view.getValue("content"))
    }

    private fun file(root: File, entry: String, name: String, data: String, modified: Long): File {
        val directory = File(root, "device/$entry").apply { mkdirs() }
        return File(directory, name).apply {
            writeText(data)
            check(setLastModified(modified))
        }
    }
}
