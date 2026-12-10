package com.fersaiyan.cyanbridge.heycyan

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RemoteCaptureTest {
    @Test
    fun requiresConsentDeduplicatesAndStopsBeforeReturningANewFileId() = runBlocking {
        val sent = mutableListOf<CaptureCommand>()
        val started = CompletableDeferred<Unit>()
        var now = 100L
        val capture = RemoteCapture(this, { true }, send = { command, onSent ->
            sent += command
            onSent()
            when (command) {
                CaptureCommand.START_VIDEO -> {
                    started.complete(Unit)
                    CaptureReply(1, 0, 2)
                }
                CaptureCommand.STOP_VIDEO -> CaptureReply(1, 0, 0)
                else -> error("unexpected command")
            }
        }, baseline = { setOf("/files/previous.mp4") }, finish = { kind, paths ->
            assertEquals(MediaKind.VIDEO, kind)
            assertEquals(setOf("/files/previous.mp4"), paths)
            1 to "new-file-id"
        }, elapsed = { now }, log = {})
        val request = buildJsonObject { put("confirmed", true); put("request_id", "video-start-01") }
        fun status() = capture.invoke("get_recording_status", buildJsonObject {})
        assertEquals(JsonPrimitive("remote_control_disabled"), capture.invoke("start_video", request)["status"])
        val authorizedIds = mutableListOf<String>()
        capture.onAuthorizedRecording = { authorizedIds.add(it) }
        capture.allow(true)
        assertEquals(JsonPrimitive("explicit_confirmation_required"),
            capture.invoke("start_video", buildJsonObject {})["status"])
        assertEquals(JsonPrimitive("accepted"), capture.invoke("start_video", request)["status"])
        assertEquals(JsonPrimitive("duplicate_request"), capture.invoke("start_video", request)["status"])
        withTimeout(5_000) {
            started.await()
            while (status()["status"] != JsonPrimitive("recording")) yield()
        }
        now += 1_000
        assertEquals(JsonPrimitive(1_000L), status()["duration_ms"])
        assertEquals(JsonNull, status()["media_id"])
        withTimeout(5_000) { capture.stopBeforeDisconnect() }
        assertEquals(listOf(CaptureCommand.START_VIDEO, CaptureCommand.STOP_VIDEO), sent)
        assertEquals(JsonPrimitive("complete"), status()["status"])
        assertEquals(JsonPrimitive("new-file-id"), status()["media_id"])
        assertTrue(authorizedIds.isEmpty())
    }
    @Test
    fun unavailableIndexDoesNotPreventPhotoAndCannotYieldAnOldId() = runBlocking {
        var sent = 0
        val capture = RemoteCapture(this, { true }, send = { command, onSent ->
            assertEquals(CaptureCommand.PHOTO, command)
            sent++
            onSent()
            CaptureReply(1, 0, 1)
        }, baseline = { throw java.io.EOFException() }, finish = { _, paths ->
            assertNull(paths)
            1 to "unverified-id"
        }, elapsed = { 100L }, log = {})
        capture.allow(true)
        capture.invoke("capture_photo", buildJsonObject { put("confirmed", true); put("request_id", "photo-001") })
        val result = awaitResult(capture, "file_pending")
        assertEquals(1, sent)
        assertEquals(JsonPrimitive(true), result["ble_sent"])
        assertEquals(JsonPrimitive(true), result["command_confirmed"])
        assertEquals(JsonNull, result["media_id"])
    }

    @Test
    fun audioStopIsConfirmedBeforeHttpAndRemainsConfirmedWhenHttpFails() = runBlocking {
        val sent = mutableListOf<CaptureCommand>()
        val failedImport = CompletableDeferred<Unit>()
        val capture = RemoteCapture(this, { true }, send = { command, onSent ->
            sent += command
            onSent()
            CaptureReply(1, 0, if (command == CaptureCommand.START_AUDIO) 8 else 0)
        }, baseline = { null }, finish = { _, _ ->
            assertEquals(listOf(CaptureCommand.START_AUDIO, CaptureCommand.STOP_AUDIO), sent)
            failedImport.await()
            throw java.io.EOFException("sensitive raw data")
        }, elapsed = { 100L }, log = {})
        capture.allow(true)
        capture.invoke("start_audio", buildJsonObject { put("confirmed", true); put("request_id", "audio-001") })
        awaitResult(capture, "recording")
        capture.stopLocally()
        val importing = awaitResult(capture, "importing")
        assertEquals(JsonPrimitive(true), importing["command_confirmed"])
        assertFalse(capture.canStop)
        failedImport.complete(Unit)
        val pending = awaitResult(capture, "file_pending")
        assertEquals(JsonPrimitive(true), pending["command_confirmed"])
        assertEquals(JsonPrimitive("EOFException"), pending["import_error"])
        assertEquals(JsonNull, pending["media_id"])
    }

    @Test
    fun signedFfPhotoIsConfirmedByNotificationAndAssociatedWithNewFile() = runBlocking {
        var notify: () -> Unit = {}
        val capture = RemoteCapture(this, { true }, send = { _, onSent ->
            onSent()
            notify()
            CaptureReply(1, -1, 0)
        }, baseline = { setOf("/files/old.jpg") }, finish = { kind, paths ->
            assertEquals(MediaKind.PHOTO, kind)
            assertEquals(setOf("/files/old.jpg"), paths)
            1 to "new-photo-id"
        }, elapsed = { 100L }, log = {})
        notify = { capture.photoReady(100L) }
        capture.allow(true)
        capture.invoke("capture_photo", request("photo-ff-001"))
        val result = awaitResult(capture, "complete")
        assertEquals(JsonPrimitive("photo_ready_notification"), result["confirmation_source"])
        assertEquals(JsonPrimitive("new-photo-id"), result["media_id"])
        assertEquals(JsonPrimitive(-1), result["ble_reply"]?.jsonObject?.get("error"))
    }

    @Test
    fun signedFfStartKeepsVideoStoppableAndFinalizedCountTriggersImport() = runBlocking {
        val sent = mutableListOf<CaptureCommand>()
        val countsBefore = MediaCounts(4, 1, 1)
        val capture = RemoteCapture(this, { true }, send = { command, onSent ->
            sent += command
            onSent()
            CaptureReply(1, -1, 0)
        }, baseline = { setOf("/files/old.mp4") }, finish = { _, _ ->
            assertEquals(listOf(CaptureCommand.START_VIDEO, CaptureCommand.STOP_VIDEO), sent)
            1 to "new-video-id"
        }, readCounts = { countsBefore }, elapsed = { 100L }, log = {})
        val authorizedIds = mutableListOf<String>()
        capture.onAuthorizedRecording = { authorizedIds.add(it) }
        capture.allow(true)
        capture.allowRecordingSharing(true)
        capture.invoke("start_video", request("video-ff-001"))
        val possible = awaitResult(capture, "recording_possible")
        assertEquals(JsonPrimitive(false), possible["recording_confirmed"])
        assertTrue(capture.canStop)
        capture.invoke("stop_video", request("video-ff-stop"))
        val stopped = awaitResult(capture, "stop_unconfirmed")
        assertEquals(JsonPrimitive(true), stopped["ble_sent"])
        assertEquals(JsonPrimitive(false), stopped["command_confirmed"])
        capture.observeCounts(countsBefore.copy(photos = 5))
        assertTrue(capture.canStop)
        capture.observeCounts(countsBefore.copy(videos = 2))
        val result = awaitResult(capture, "complete")
        assertEquals(JsonPrimitive("video-ff-001"), result["capture_request_id"])
        assertEquals(JsonPrimitive("ble_media_count"), result["confirmation_source"])
        assertEquals(JsonPrimitive("new-video-id"), result["media_id"])
        assertFalse(capture.canStop)
        assertEquals(listOf("new-video-id"), authorizedIds)
    }

    private fun request(id: String) = buildJsonObject { put("confirmed", true); put("request_id", id) }

    private suspend fun awaitResult(capture: RemoteCapture, expected: String): JsonObject = withTimeout(5_000) {
        var result = capture.invoke("get_recording_status", buildJsonObject {})
        while (result["status"] != JsonPrimitive(expected)) {
            kotlinx.coroutines.delay(10)
            result = capture.invoke("get_recording_status", buildJsonObject {})
        }
        result
    }
}
