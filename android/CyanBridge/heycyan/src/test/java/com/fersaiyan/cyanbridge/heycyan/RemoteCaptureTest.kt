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
        val capture = RemoteCapture(this, { true }, send = {
            sent += it
            when (it) {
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
        capture.allow(true)
        assertEquals(JsonPrimitive("explicit_confirmation_required"),
            capture.invoke("start_video", buildJsonObject {})["status"])
        assertEquals(JsonPrimitive("preparing"), capture.invoke("start_video", request)["status"])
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
    }
}
