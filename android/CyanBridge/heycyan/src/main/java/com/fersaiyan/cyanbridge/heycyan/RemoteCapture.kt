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
    private val send: suspend (CaptureCommand) -> CaptureReply?,
    private val baseline: suspend () -> Set<String>,
    private val finish: suspend (MediaKind, Set<String>) -> Pair<Int, String?>,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = { Log.i("CyanBridgeMedia", it) },
) {
    private data class Take(val id: String, val kind: MediaKind, val before: Set<String>, val sentAt: Long)
    private var take: Take? = null
    private var job: Job? = null
    private var stopRequested = false
    private var confirmedAt: Long? = null
    private var finalDuration: Long? = null
    private var operation: String? = null
    private var mediaId: String? = null
    private var outcome = "idle"
    private var reply: CaptureReply? = null
    private val requests = mutableMapOf<String, CaptureCommand>()

    var enabled by mutableStateOf(false)
        private set
    var description by mutableStateOf("Controlo remoto desativado.")
        private set
    var canStop by mutableStateOf(false)
        private set

    val busy: Boolean get() = job?.isActive == true || take != null

    fun allow(value: Boolean) {
        enabled = value
        if (!value) stopLocally()
        if (!busy) description = if (value) "Controlo remoto autorizado nesta sessão." else "Controlo remoto desativado."
    }

    fun stopLocally() {
        val current = take
        if (current == null && job?.isActive == true && outcome == "preparing") {
            job?.cancel()
            update("cancelled", "Captura cancelada antes do comando BLE.")
        } else if (current != null) {
            stopRequested = true
            if (job?.isActive != true) stop(current, operation ?: current.id)
        }
    }

    fun disconnected() {
        val wasRecording = take != null
        mediaId = null
        operation = null
        finalDuration = null
        enabled = false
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
            val current = take?.takeIf { it.kind == command.kind } ?: return status("no_matching_recording")
            requests[id] = command
            stopRequested = true
            operation = id
            if (job?.isActive != true) stop(current, id)
        }
        return status()
    }

    private fun start(command: CaptureCommand, id: String) {
        operation = id
        mediaId = null
        finalDuration = null
        reply = null
        stopRequested = false
        update("preparing", "A verificar o catálogo dos óculos antes da captura…")
        job = scope.launch {
            try {
                val before = baseline()
                delay(1_500) // Give the firmware time to exit transfer mode.
                if (!enabled || !connected()) {
                    update("cancelled", "Captura cancelada antes do comando BLE.")
                    return@launch
                }
                val current = Take(id, command.kind, before, elapsed())
                if (command.kind != MediaKind.PHOTO) {
                    take = current
                    canStop = true
                }
                update("awaiting_ack", "Comando enviado. A aguardar resposta BLE…")
                reply = send(command)
                log("capture_ble_ack_ms=${elapsed() - current.sentAt} " +
                    "confirmed=${reply?.confirms(command) == true}")
                if (reply?.confirms(command) == true) {
                    if (command.kind == MediaKind.PHOTO) import(current)
                    else {
                        confirmedAt = elapsed()
                        update("recording", "Gravação ${command.kind.name.lowercase()} confirmada.")
                    }
                } else {
                    if (reply?.let { it.type == 1 && it.error != 0 } == true && !stopRequested) clearTake()
                    update("unconfirmed", "Os óculos não confirmaram o comando. Verifica os indicadores físicos.")
                }
                if (stopRequested && take != null) stopNow(current)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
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
        update("stopping", "A parar a gravação nos óculos…")
        val command = if (current.kind == MediaKind.VIDEO) CaptureCommand.STOP_VIDEO else CaptureCommand.STOP_AUDIO
        try {
            reply = send(command)
            if (reply?.confirms(command) != true) {
                update("stop_unconfirmed", "Paragem por confirmar. Usa o botão físico se os óculos continuarem a gravar.")
                return
            }
            finalDuration = durationMs()
            clearTake()
            import(current)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            update("failed", "Falha após pedido de paragem · ${(error as? SyncFailure)?.stage ?: error.javaClass.simpleName}.")
        }
    }

    private suspend fun import(current: Take) {
        update("importing", "Comando confirmado. A procurar o novo ficheiro…")
        val ended = elapsed()
        delay(700)
        val (matches, id) = finish(current.kind, current.before)
        mediaId = id
        log("command_to_catalogue_ms=${elapsed() - current.sentAt} " +
            "finalization_to_catalogue_ms=${elapsed() - ended} candidates=$matches")
        when {
            matches > 1 -> update("ambiguous", "Há vários ficheiros novos do mesmo tipo. Nenhum foi atribuído ao comando.")
            id == null -> update("file_pending", "Novo ficheiro ainda sem identificação confirmada. Consulta a sincronização.")
            else -> update("complete", "Novo ficheiro guardado no Pixel.")
        }
    }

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
        put("media_id", mediaId?.takeIf { error == null }?.let(::JsonPrimitive) ?: JsonNull)
        put("recording_kind", take?.kind?.name?.lowercase()?.let(::JsonPrimitive) ?: JsonNull)
        put("recording_confirmed", take != null && confirmedAt != null && connected())
        put("duration_ms", (durationMs() ?: finalDuration)?.let(::JsonPrimitive) ?: JsonNull)
        reply?.let {
            putJsonObject("ble_reply") { put("type", it.type); put("error", it.error); put("work", it.work) }
        }
    }
}
