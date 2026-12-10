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
        val newer = file(root, "first", "20241210100100000.jpg", "new", 10_000)
        val older = file(root, "second", "20241210100000000.jpg", "old", 20_000)
        val privatePhoto = file(root, "third", "20241210100200000.jpg", "private", 30_000)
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
    fun usesImportTimeForLegacyClockDates() {
        val root = temp.newFolder()
        val importedAt = 1_767_225_600_000L
        val valid = file(root, "first", "20241210100100000.jpg", "old", importedAt - 1_000)
        val invalid = file(root, "second", "20000101100000000.jpg", "new", importedAt)
        val catalogue = DeviceMcpCatalogue(LocalMediaStore(root))
        catalogue.setMode(DeviceMcpMode.PERMANENT)
        assertTrue(catalogue.approve(valid))
        assertTrue(catalogue.approve(invalid))
        val first = catalogue.list(2, "image", null).getValue("items").jsonArray.first().jsonObject
        assertEquals(importedAt, first.getValue("source_ms").jsonPrimitive.long)
        assertEquals("new", Base64.getDecoder().decode(catalogue.content(null).getValue("data").jsonPrimitive.content).decodeToString())
    }

    @Test
    fun publishesCaptureToolsOnlyWhenConnectedToTheControlService() {
        val catalogue = DeviceMcpCatalogue(LocalMediaStore(temp.newFolder()))
        val list = """{"jsonrpc":"2.0","id":9,"method":"tools/list"}"""
        fun tools(protocol: DeviceMcpProtocol) =
            protocol.handle(list)!!.getValue("result").jsonObject.getValue("tools").jsonArray.map { it.jsonObject }
        assertFalse(tools(DeviceMcpProtocol(catalogue)).any { it["name"] == JsonPrimitive("capture_photo") })
        val withCapture = DeviceMcpProtocol(catalogue, capture = { _, _ -> buildJsonObject {} })
        for (command in CaptureCommand.entries) {
            val tool = tools(withCapture).single { it["name"] == JsonPrimitive(command.tool) }
            val annotations = tool.getValue("annotations").jsonObject
            assertEquals(JsonPrimitive(false), annotations["readOnlyHint"])
            val required = tool.getValue("inputSchema").jsonObject.getValue("required").jsonArray
            assertEquals(setOf(JsonPrimitive("confirmed"), JsonPrimitive("request_id")), required.toSet())
        }
        assertTrue(tools(withCapture).any { it["name"] == JsonPrimitive("get_recording_status") })
    }

    @Test
    fun validatesCommandReplyAgainstTheExpectedWorkMode() {
        assertTrue(CaptureReply(1, 0, 2).confirms(CaptureCommand.START_VIDEO))
        assertTrue(CaptureReply(1, 0, 8).confirms(CaptureCommand.START_AUDIO))
        assertFalse(CaptureReply(1, 0, 2).confirms(CaptureCommand.START_AUDIO))
        assertFalse(CaptureReply(1, 0, 8).confirms(CaptureCommand.STOP_AUDIO))
        assertTrue(CaptureReply(1, 0, 0).confirms(CaptureCommand.STOP_VIDEO))
        assertFalse(CaptureReply(1, 1, 0).confirms(CaptureCommand.PHOTO))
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

    @Test
    fun videoRequiresExplicitApprovalAndCanBeReadInBoundedRanges() {
        val root = temp.newFolder()
        val video = file(root, "video", "clip.mp4", "fixture-data", 20_000)
        val catalogue = DeviceMcpCatalogue(LocalMediaStore(root))
        catalogue.setMode(DeviceMcpMode.PERMANENT)
        assertFalse(catalogue.approve(video, automatic = true))
        assertTrue(catalogue.list(5, "video", null).getValue("items").jsonArray.isEmpty())
        assertTrue(catalogue.approve(video))
        val item = catalogue.list(5, "video", null, 4).getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(false), item["inline_available"])
        assertEquals(JsonPrimitive(true), item["range_available"])
        val id = item.getValue("id").jsonPrimitive.content
        assertEquals("media_too_large", assertThrows(IllegalStateException::class.java) {
            catalogue.content(id, 4)
        }.message)
        val chunk = catalogue.content(id, 4, offset = 4)
        assertEquals(JsonPrimitive(8L), chunk.getValue("_meta").jsonObject["next_offset"])
        val blob = chunk.getValue("resource").jsonObject.getValue("blob").jsonPrimitive.content
        assertEquals("ure-", Base64.getDecoder().decode(blob).decodeToString())
        catalogue.setMode(DeviceMcpMode.PRIVATE)
        assertThrows(IllegalStateException::class.java) { catalogue.content(id, 4, offset = 0) }
    }

    private fun file(root: File, entry: String, name: String, data: String, modified: Long): File {
        val directory = File(root, "device/$entry").apply { mkdirs() }
        return File(directory, name).apply {
            writeText(data)
            check(setLastModified(modified))
        }
    }
}
