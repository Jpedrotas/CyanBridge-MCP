package com.fersaiyan.cyanbridge.heycyan

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

internal enum class CaptureCommand(val tool: String, val opcode: Byte, val kind: MediaKind, val starts: Boolean) {
    PHOTO("capture_photo", 0x01, MediaKind.PHOTO, true),
    START_VIDEO("start_video", 0x02, MediaKind.VIDEO, true),
    STOP_VIDEO("stop_video", 0x03, MediaKind.VIDEO, false),
    START_AUDIO("start_audio", 0x08, MediaKind.AUDIO, true),
    STOP_AUDIO("stop_audio", 0x0c, MediaKind.AUDIO, false),
}

internal data class CaptureReply(val type: Int, val error: Int, val work: Int) {
    fun confirms(command: CaptureCommand): Boolean = type == 1 && error == 0 && when (command) {
        CaptureCommand.PHOTO -> work == 0 || work == 1
        CaptureCommand.START_VIDEO -> work == 2
        CaptureCommand.START_AUDIO -> work == 8
        CaptureCommand.STOP_VIDEO, CaptureCommand.STOP_AUDIO -> work == 0
    }

    override fun toString() = "type=$type error=$error work=$work"
}

internal class RemoteCapture(
    private val scope: CoroutineScope,
    private val connected: () -> Boolean,
    private val send: suspend (CaptureCommand, () -> Unit) -> CaptureReply?,
    private val baseline: suspend (MediaCounts?) -> Set<String>?,
    private val finish: suspend (MediaKind, Set<String>?) -> Pair<Int, String?>,
    private val readCounts: suspend () -> MediaCounts? = { null },
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = { Log.i("CyanBridgeMedia", it) },
) {
    private data class Take(val id: String, val kind: MediaKind, val before: Set<String>?, val counts: MediaCounts?,
                            val sentAt: Long, val sharingGrant: Long? = null)
    private var pending: Take? = null
    private var retryAt = 0L
    private var pendingUntil = 0L
    private var confirmation: String? = null
    private var photoSentAt: Long? = null
    val observingRecording: Boolean get() = take != null && job?.isActive != true
    private var take: Take? = null
    private var job: Job? = null
    private var stopRequested = false
    private var confirmedAt: Long? = null
    private var finalDuration: Long? = null
    private var operation: String? = null
    private var captureRequest: String? = null
    private var mediaId: String? = null
    private var outcome = "idle"
    private var bleSent = false
    private var commandConfirmed = false
    private var importError: String? = null
    private var reply: CaptureReply? = null
    private val requests = mutableMapOf<String, CaptureCommand>()

    var autoShareRecordings by mutableStateOf(false)
        private set
    var onAuthorizedRecording: (String) -> Unit = {}

    private var grantVersion = 0L

    fun allowRecordingSharing(value: Boolean) {
        val allowed = value && enabled
        if (allowed == autoShareRecordings) return
        grantVersion++
        autoShareRecordings = allowed
    }

    var enabled by mutableStateOf(false)
        private set
    var description by mutableStateOf("Controlo remoto desativado.")
        private set
    var canStop by mutableStateOf(false)
        private set

    val busy: Boolean get() = job?.isActive == true || take != null

    fun allow(value: Boolean) {
        enabled = value
        if (!value) {
            allowRecordingSharing(false)
            stopLocally()
        }
        if (!busy) description = if (value) "Controlo remoto autorizado nesta sessão." else "Controlo remoto desativado."
    }

    fun stopLocally() {
        val current = take
        if (job?.isActive == true && outcome == "accepted") {
            job?.cancel()
            clearTake()
            update("cancelled", "Captura cancelada antes do comando BLE.")
        } else if (current != null) {
            stopRequested = true
            if (job?.isActive != true) stop(current, operation ?: current.id)
        }
    }

    fun photoReady(observedAt: Long): Boolean {
        val sent = photoSentAt ?: return false
        if (observedAt < sent || observedAt - sent > 8_000L) return false
        photoSentAt = null
        confirm("photo_ready_notification")
        if (outcome == "file_pending") description = "Fotografia confirmada. Ficheiro pendente de identificação."
        return true
    }

    fun observeCounts(after: MediaCounts?) {
        val current = take ?: return
        if (!observingRecording || after == null) return
        val before = current.counts ?: return
        if (!after.oneNewSince(before, current.kind)) return
        confirm("ble_media_count")
        finalDuration = durationMs()
        clearTake()
        queueImport(current)
    }

    fun retryPending(manual: Boolean): Boolean {
        val current = pending ?: return false
        if (busy || (elapsed() >= pendingUntil) || (!manual && elapsed() < retryAt)) return false
        job = scope.launch { import(current) }
        return true
    }

    fun disconnected() {
        val wasRecording = take != null
        mediaId = null
        operation = null
        captureRequest = null
        finalDuration = null
        pending = null
        photoSentAt = null
        confirmation = null
        bleSent = false
        commandConfirmed = false
        importError = null
        reply = null
        enabled = false
        allowRecordingSharing(false)
        job?.cancel()
        clearTake()
        if (wasRecording) update("connection_lost", "Ligação BLE perdida. Verifica a gravação e usa o botão físico para parar.")
        else update("idle", "Controlo remoto desativado.")
    }

    suspend fun stopBeforeDisconnect() {
        stopLocally()
        job?.join()
    }

    fun durationMs(): Long? = confirmedAt?.let { elapsed() - it }

    fun invoke(name: String, args: JsonObject): JsonObject {
        if (name == "get_recording_status") return status()
        val command = CaptureCommand.entries.firstOrNull { it.tool == name } ?: throw IllegalArgumentException()
        val id = (args["request_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id == null || !id.matches(Regex("[A-Za-z0-9_-]{8,80}")) || args["confirmed"] != JsonPrimitive(true)) {
            return status("explicit_confirmation_required")
        }
        requests[id]?.let { return status(if (it == command) "duplicate_request" else "request_id_conflict") }
        if (!connected()) return status("ble_disconnected")
        if (requests.size >= 4096) return status("request_limit")
        if (command.starts) {
            if (!enabled) return status("remote_control_disabled")
            if (busy) return status("operation_in_progress")
            requests[id] = command
            start(command, id)
        } else {
            if (outcome == "stopping") return status("operation_in_progress")
            val current = take?.takeIf { it.kind == command.kind } ?: run {
                if (!enabled || busy) return status("no_matching_recording")
                captureRequest = null
                mediaId = null
                pending = null
                photoSentAt = null
                importError = null
                finalDuration = null
                Take(id, command.kind, null, null, elapsed()).also {
                    take = it
                    canStop = true
                }
            }
            requests[id] = command
            stopRequested = true
            operation = id
            if (job?.isActive != true) stop(current, id)
        }
        return status()
    }

    private fun start(command: CaptureCommand, id: String) {
        operation = id
        captureRequest = id
        pending = null
        photoSentAt = null
        confirmation = null
        mediaId = null
        finalDuration = null
        reply = null
        stopRequested = false
        bleSent = false
        commandConfirmed = false
        importError = null
        update("accepted", "Pedido aceite. A preparar o envio por BLE…")
        val grant = grantVersion.takeIf { autoShareRecordings }
        job = scope.launch {
            try {
                // Optional evidence only. A missing or unreadable snapshot cannot veto BLE.
                val preCounts = sampleCounts()
                val before = try {
                    baseline(preCounts) ?: preCounts?.takeIf { it == MediaCounts(0, 0, 0) }?.let { emptySet() }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (!enabled || !connected()) {
                    update("cancelled", "Captura cancelada antes do comando BLE.")
                    return@launch
                }
                val current = Take(id, command.kind, before, preCounts, elapsed(), grant)
                if (command.kind != MediaKind.PHOTO) {
                    take = current
                    canStop = true
                }
                reply = send(command) {
                    bleSent = true
                    if (command == CaptureCommand.PHOTO) photoSentAt = elapsed()
                    update("awaiting_ack", "Comando BLE enviado. A aguardar resposta dos óculos…")
                }
                log("capture_ble_ack_ms=${elapsed() - current.sentAt} " +
                    "confirmed=${reply?.confirms(command) == true}")
                if (reply?.confirms(command) == true) confirm("ble_work_state")
                if (command == CaptureCommand.PHOTO && bleSent) {
                    prepareImport(current)
                    import(current)
                } else if (commandConfirmed) {
                    confirmedAt = elapsed()
                    update("recording", "Gravação ${command.kind.name.lowercase()} confirmada.")
                } else {
                    if (!bleSent) clearTake()
                    update("recording_possible", "Gravação possivelmente ativa. Podes pedir a paragem por BLE.")
                }
                if (stopRequested && take != null) stopNow(current)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!bleSent) clearTake()
                update("failed", "Falha na captura · ${(error as? SyncFailure)?.stage ?: error.javaClass.simpleName}.")
            }
        }
    }

    private fun stop(current: Take, requestId: String) {
        operation = requestId
        job = scope.launch { stopNow(current) }
    }

    private suspend fun stopNow(current: Take) {
        if (!connected()) return
        stopRequested = false
        bleSent = false
        commandConfirmed = false
        confirmation = null
        reply = null
        update("stopping", "Pedido de paragem aceite…")
        val command = if (current.kind == MediaKind.VIDEO) CaptureCommand.STOP_VIDEO else CaptureCommand.STOP_AUDIO
        try {
            reply = send(command) {
                bleSent = true
                description = "Comando de paragem enviado por BLE…"
            }
            if (reply?.confirms(command) == true) confirm("ble_work_state")
            if (!commandConfirmed) {
                update("stop_unconfirmed", "Paragem por confirmar. Usa o botão físico se os óculos continuarem a gravar.")
                return
            }
            finalDuration = durationMs()
            clearTake()
            prepareImport(current)
            import(current)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            update("failed", "Falha após pedido de paragem · ${(error as? SyncFailure)?.stage ?: error.javaClass.simpleName}.")
        }
    }

    private fun confirm(evidence: String) {
        commandConfirmed = true
        if (confirmation == null) confirmation = evidence
    }

    private fun prepareImport(current: Take) {
        pending = current
        pendingUntil = elapsed() + 120_000L
    }

    private fun queueImport(current: Take) {
        prepareImport(current)
        job = scope.launch { import(current) }
    }

    private suspend fun import(current: Take) {
        importError = null
        update("importing", "A procurar um novo ficheiro dos óculos…")
        val ended = elapsed()
        delay(1_500)
        val before = current.counts
        if (!commandConfirmed && before != null && sampleCounts()?.oneNewSince(before, current.kind) == true) {
            confirm("ble_media_count")
        }
        val (matches, id) = try {
            finish(current.kind, current.before)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val failure = error as? SyncFailure
            importError = if (failure != null) "${failure.stage} · ${failure.detail}" else error.javaClass.simpleName
            retryAt = elapsed() + 5_000L
            update("file_pending", "${confirmationMessage()} Ficheiro pendente · $importError.")
            return
        }
        mediaId = id.takeIf { current.before != null && matches == 1 }
        retryAt = elapsed() + 5_000L
        mediaId?.let { id ->
            confirm("new_file")
            if (current.kind != MediaKind.PHOTO && current.sharingGrant == grantVersion && autoShareRecordings && enabled) {
                onAuthorizedRecording(id)
            }
        }
        if (current.before == null || matches > 1 || mediaId != null) pending = null
        log("command_to_catalogue_ms=${elapsed() - current.sentAt} " +
            "finalization_to_catalogue_ms=${elapsed() - ended} candidates=$matches")
        when {
            current.before == null -> update("file_pending", "${confirmationMessage()} Ficheiro pendente de identificação por falta de índice de referência.")
            matches > 1 -> update("ambiguous", "Há vários ficheiros novos do mesmo tipo. Nenhum foi atribuído ao comando.")
            mediaId == null -> update("file_pending", "${confirmationMessage()} Ficheiro pendente de identificação.")
            else -> update("complete", "Novo ficheiro guardado no Pixel.")
        }
    }

    private suspend fun sampleCounts(): MediaCounts? = try {
        readCounts()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private fun confirmationMessage() =
        if (commandConfirmed) "Comando confirmado." else "Comando sem confirmação independente."

    private fun clearTake() {
        take = null
        confirmedAt = null
        canStop = false
    }

    private fun update(code: String, text: String) {
        outcome = code
        description = text
    }

    private fun status(error: String? = null) = buildJsonObject {
        put("status", error ?: outcome)
        put("remote_control_enabled", enabled)
        put("connected", connected())
        put("operation_id", operation?.let(::JsonPrimitive) ?: JsonNull)
        put("capture_request_id", captureRequest?.let(::JsonPrimitive) ?: JsonNull)
        put("ble_sent", bleSent)
        put("command_confirmed", commandConfirmed)
        confirmation?.let { put("confirmation_source", it) }
        put("recording_possible", take != null && connected())
        put("file_imported", mediaId != null)
        importError?.let { put("import_error", it) }
        put("media_id", mediaId?.takeIf { error == null }?.let(::JsonPrimitive) ?: JsonNull)
        put("recording_kind", take?.kind?.name?.lowercase()?.let(::JsonPrimitive) ?: JsonNull)
        put("recording_confirmed", take != null && confirmedAt != null && connected())
        put("duration_ms", (durationMs() ?: finalDuration)?.let(::JsonPrimitive) ?: JsonNull)
        reply?.let {
            putJsonObject("ble_reply") { put("type", it.type); put("error", it.error); put("work", it.work) }
        }
    }
}
