package com.fersaiyan.cyanbridge.heycyan

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyListener
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyRsp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class MediaCounts(val photos: Int, val videos: Int, val audio: Int) {
    fun oneNewSince(before: MediaCounts, kind: MediaKind): Boolean = this == when (kind) {
        MediaKind.PHOTO -> before.copy(photos = before.photos + 1)
        MediaKind.VIDEO -> before.copy(videos = before.videos + 1)
        MediaKind.AUDIO -> before.copy(audio = before.audio + 1)
    }
}

internal class MediaSession(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var onCommitted: (File) -> Unit = {}
    private val store = LocalMediaStore(File(context.noBackupFilesDir, "glasses-media"))
    private val hotspot = GlassesHotspot(context)
    private val photoHint = Channel<Long>(Channel.CONFLATED)
    private val requested = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null
    private var closingJob: Job? = null
    private var pendingCredentials: CompletableDeferred<AqcHotspotProtocol.HotspotCredentials>? = null
    private val framing = HotspotAnnouncementFrames()

    private var selected: NearbyGlasses? = null
    private var activeImport: Job? = null
    private val bleControl = Mutex()
    private var transferExitAt: Long? = null
    private data class IndexSnapshot(val items: List<RemoteMedia>, val observedAt: Long)
    private var indexSnapshot: IndexSnapshot? = null
    private var coveredCounts: MediaCounts? = null
    private var coveredAt = 0L

    suspend fun stopRecordingBeforeDisconnect() {
        capture.allow(false)
        withTimeoutOrNull(9_000) { capture.stopBeforeDisconnect() }
    }
    val capture = RemoteCapture(scope, { selected != null },
        send = { command, onSent ->
            if (command.starts) transferLock.withLock {
                waitAfterTransfer()
                sendCapture(command, onSent)
            } else sendCapture(command, onSent)
        },
        readCounts = {
            activeImport?.cancel()
            transferLock.withLock {
                waitAfterTransfer()
                readCounts(LargeDataHandler.getInstance())
            }
        },
        baseline = { observed ->
            indexSnapshot?.takeIf { SystemClock.elapsedRealtime() - it.observedAt <= 120_000L }?.items
                ?.takeIf { items ->
                    observed == MediaCounts(
                        items.count { it.kind == MediaKind.PHOTO },
                        items.count { it.kind == MediaKind.VIDEO },
                        items.count { it.kind == MediaKind.AUDIO },
                    )
                }?.mapTo(mutableSetOf(), RemoteMedia::path)
        },
        finish = { kind, before ->
            val device = checkNotNull(selected)
            var matches = emptyList<RemoteMedia>()
            transferLock.withLock {
                import(device, LargeDataHandler.getInstance(),
                    include = { before == null || (it.kind == kind && it.path !in before) },
                    onIndex = { items ->
                        val paths = items.mapTo(mutableSetOf(), RemoteMedia::path)
                        matches = if (before == null || !paths.containsAll(before)) emptyList()
                        else items.filter { it.kind == kind && it.path !in before }
                    })
                val file = matches.singleOrNull()?.let { store.target(device.address, it) }
                val id = file?.takeIf { store.owns(it) && it.length() > 0 }
                    ?.let { DeviceMcpCatalogue.fileId(it, it.lastModified(), it.length()) }
                matches.size to id
            }
        },
    )

    private val preferences = context.getSharedPreferences("local-sync", Context.MODE_PRIVATE)
    var automatic by mutableStateOf(preferences.getBoolean("automatic", false))
        private set

    fun setAutomaticSync(value: Boolean) {
        automatic = value
        preferences.edit().putBoolean("automatic", value).apply()
    }
    var counts by mutableStateOf<MediaCounts?>(null)
        private set
    var battery by mutableStateOf<Int?>(null)
        private set
    var available by mutableStateOf<List<String>>(emptyList())
        private set
    var local by mutableStateOf<List<File>>(emptyList())
        private set
    var syncing by mutableStateOf(false)
        private set
    var transferProgress by mutableStateOf<Float?>(null)
        private set
    var transfer by mutableStateOf("Sincronização automática desativada.")
        private set

    var clockStatus by mutableStateOf("")
        private set
    var syncDiagnostic by mutableStateOf("")
        private set

    init {
        scope.launch { local = withContext(Dispatchers.IO) { store.entries() } }
    }

    fun addTestPhoto() {
        scope.launch {
            runCatching {
                val name = "cyanbridge-pixel-test.png"
                val item = checkNotNull(RemoteMedia.parse("/files/$name", "/files/"))
                transferLock.withLock {
                    withContext(Dispatchers.IO) {
                        val image = context.assets.open(name).use { it.readBytes() }
                        val fixture = object : GlassesMediaSource {
                            override fun list() = listOf(item)
                            override fun open(item: RemoteMedia) =
                                MediaDownload(image.inputStream(), image.size.toLong())
                        }
                        store.reconcile("cyanbridge-test", fixture)
                        store.entries()
                    }
                }
            }.onSuccess { local = it }
        }
    }

    fun request() { requested.trySend(Unit) }

    fun packet(data: ByteArray) {
        val waiter = pendingCredentials ?: return
        val payload = framing.accept(data) ?: return
        if (payload.size == 1 && payload[0] == 3.toByte()) {
            waiter.completeExceptionally(SyncFailure("Comando BLE de hotspot", "firmware respondeu com NAK 0x03"))
            return
        }
        AqcHotspotProtocol.parseHotspotAnnouncement(payload)?.let { waiter.complete(it) }
    }

    fun start(device: NearbyGlasses) {
        stop()
        job = scope.launch {
            closingJob?.join()
            val sdk = LargeDataHandler.getInstance()
            val clockReply = transferLock.withLock {
                val clock = CompletableDeferred<Unit>()
                val sent = runCatching { sdk.syncTime { _, _ -> clock.complete(Unit) } }
                    .onFailure { Log.w("HeyCyanMedia", "Falha ao enviar hora BLE: ${it.javaClass.simpleName}") }
                sent.isSuccess && withTimeoutOrNull(2_000) { clock.await(); true } == true
            }
            clockStatus = if (clockReply) "Relógio: os óculos responderam à sincronização."
                else "Relógio: sem resposta BLE à sincronização."
            selected = device
            Log.i("HeyCyanMedia", "clock_reply=$clockReply")
            val listenerId = "heycyan-local-" + SystemClock.elapsedRealtimeNanos()
            val sessionJob = coroutineContext[Job]
            val captureListener = object : GlassesDeviceNotifyListener() {
                override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
                    if (response.loadData.getOrNull(6) == 2.toByte()) {
                        val observed = SystemClock.elapsedRealtime()
                        Log.i("CyanBridgeMedia", "capture_ble_hint_elapsed_ms=$observed")
                        scope.launch {
                            if (sessionJob?.isActive == true && !capture.photoReady(observed)) {
                                photoHint.trySend(observed)
                            }
                        }
                    }
                }
            }
            sdk.addOutDeviceListener(7109, captureListener)
            sdk.addBatteryCallBack(listenerId) { _, response ->
                val level = runCatching {
                    response.javaClass.getDeclaredField("battery").apply { isAccessible = true }.getInt(response)
                }.getOrNull()
                scope.launch { if (sessionJob?.isActive == true) battery = level?.takeIf { it in 0..100 } }
            }
            var nextAttempt = 0L
            var consecutiveFailures = 0
            var nextBattery = 0L
            var manual = false
            var captureAt: Long? = null
            try {
                while (isActive) {
                    manual = requested.tryReceive().isSuccess || manual
                    captureAt = photoHint.tryReceive().getOrNull() ?: captureAt
                    val now = SystemClock.elapsedRealtime()
                    if (!capture.busy && now >= nextBattery) {
                        sdk.syncBattery()
                        nextBattery = now + 30_000
                    }
                    val current = if (!capture.busy || capture.observingRecording) transferLock.withLock {
                        if (!capture.busy || capture.observingRecording) readCounts(sdk) else counts
                    } else counts
                    if (capture.observingRecording) capture.observeCounts(current)
                    val retrying = (manual || automatic) && capture.retryPending(manual)
                    if (retrying) manual = false
                    counts = current
                    val hasMedia = current != null && (current.photos > 0 || current.videos > 0 || current.audio > 0)
                    val shouldImport = automatic && now >= nextAttempt &&
                        (captureAt != null || (hasMedia && (current != coveredCounts || now - coveredAt >= 300_000L)))
                    if (!capture.busy && (manual || shouldImport)) {
                        val started = SystemClock.elapsedRealtime()
                        try {
                            val count = supervisorScope {
                                val attempt = async { transferLock.withLock {
                                    if (capture.busy) throw CancellationException("capture_priority")
                                    import(device, sdk)
                                } }
                                activeImport = attempt
                                try {
                                    attempt.await()
                                } finally {
                                    activeImport = null
                                }
                            }
                            val completed = SystemClock.elapsedRealtime()
                            Log.i("CyanBridgeMedia", "import_elapsed_ms=${completed - started} new_items=$count" +
                                (captureAt?.let { " ble_hint_to_import_end_ms=${completed - it}" } ?: ""))
                            nextAttempt = 0L
                            consecutiveFailures = 0
                        } catch (error: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw error
                            transfer = "Sincronização suspensa para o comando BLE."
                        } catch (error: Exception) {
                            val failure = error as? SyncFailure
                            val stage = failure?.stage ?: "Armazenamento local"
                            val detail = failure?.detail ?: localFailureDetail(error)
                            val seconds = (8 shl consecutiveFailures.coerceAtMost(4)).coerceAtMost(120)
                            consecutiveFailures++
                            transfer = "Sincronização interrompida · $stage · $detail."
                            Log.w("HeyCyanMedia", "$stage · $detail")
                            nextAttempt = SystemClock.elapsedRealtime() + seconds * 1_000L
                            if (automatic) transfer += " Nova tentativa automática em $seconds s."
                        }
                    }
                    manual = false
                    captureAt = null
                    withTimeoutOrNull(2_000) {
                        select<Unit> {
                            requested.onReceive { manual = true }
                            photoHint.onReceive { captureAt = it }
                        }
                    }
                }
            } finally {
                sdk.removeBatteryCallBack(listenerId)
                sdk.removeOutDeviceListener(7109)
            }
        }
    }

    fun stop() {
        selected = null
        indexSnapshot = null
        coveredCounts = null
        coveredAt = 0L
        capture.disconnected()
        job?.let {
            it.cancel()
            closingJob = it
        }
        job = null
        requested.tryReceive()
        photoHint.tryReceive()
        counts = null
        battery = null
        available = emptyList()
        syncDiagnostic = ""
        clockStatus = ""
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private suspend fun waitAfterTransfer() {
        transferExitAt?.let { delay((1_500L - (SystemClock.elapsedRealtime() - it)).coerceAtLeast(0L)) }
    }

    private suspend fun sendCapture(command: CaptureCommand, onSent: () -> Unit): CaptureReply? = bleControl.withLock {
        check(selected != null)
        val result = CompletableDeferred<CaptureReply>()
        LargeDataHandler.getInstance().glassesControl(byteArrayOf(0x02, 0x01, command.opcode)) { _, reply ->
            if (reply != null) result.complete(CaptureReply(reply.dataType, reply.errorCode, reply.workTypeIng))
        }
        onSent()
        withTimeoutOrNull(4_000) { result.await() }
    }

    private suspend fun readCounts(sdk: LargeDataHandler): MediaCounts? = bleControl.withLock {
        val result = CompletableDeferred<MediaCounts?>()
        sdk.glassesControl(byteArrayOf(0x02, 0x04)) { _, reply ->
            result.complete(if (reply.dataType == 4) MediaCounts(reply.imageCount, reply.videoCount, reply.recordCount) else null)
        }
        withTimeoutOrNull(1_500) { result.await() }
    }

    fun refreshLocal() {
        scope.launch {
            transferLock.withLock { local = withContext(Dispatchers.IO) { store.entries() } }
        }
    }

    private suspend fun import(
        device: NearbyGlasses,
        sdk: LargeDataHandler,
        include: (RemoteMedia) -> Boolean = { true },
        onIndex: (List<RemoteMedia>) -> Unit = {},
    ): Int {
        syncing = true
        transferProgress = null
        return try {
            val count = importFromGlasses(device, sdk, include, onIndex)
            transfer = when (count) {
                0 -> "Catálogo atualizado. Nenhum ficheiro por importar."
                1 -> "1 ficheiro novo guardado."
                else -> "$count ficheiros novos guardados."
            }
            count
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val failure = error as? SyncFailure
            transfer = "Sincronização interrompida · ${failure?.stage ?: localFailureDetail(error)}."
            throw error
        } finally {
            transferProgress = null
            syncing = false
        }
    }

    private suspend fun importFromGlasses(
        device: NearbyGlasses,
        sdk: LargeDataHandler,
        include: (RemoteMedia) -> Boolean = { true },
        onIndex: (List<RemoteMedia>) -> Unit = {},
    ): Int {
        waitAfterTransfer()
        var modeSent = false
        syncDiagnostic = ""
        val versions = CompletableDeferred<Pair<String?, String?>>()
        syncStep("Consulta BLE do firmware") {
            sdk.syncDeviceInfo { _, reply -> versions.complete(reply?.firmwareVersion to reply?.wifiFirmwareVersion) }
        }
        val (bleVersion, wifiVersion) = withTimeoutOrNull(1_500) { versions.await() } ?: (null to null)
        val isC11 = listOf(bleVersion, wifiVersion).any {
            it?.trim()?.startsWith("C11M10A", ignoreCase = true) == true
        }
        val preferAqc = listOf(bleVersion, wifiVersion).any(AqcHotspotProtocol::isAqcFirmware)
        val command = if (isC11) AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT_24GHZ
            else AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT
        val firmware = "BLE ${safeFirmware(bleVersion)} · Wi-Fi ${safeFirmware(wifiVersion)}"
        val ip = java.util.concurrent.atomic.AtomicReference<String?>()
        val wifiEvent = java.util.concurrent.atomic.AtomicReference<GlassesWifiNotify.WifiError?>()
        val listener = object : GlassesDeviceNotifyListener() {
            override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
                when (val notify = GlassesWifiNotify.parse(response.loadData)) {
                    is GlassesWifiNotify.GlassesIp -> ip.set(notify.ip)
                    is GlassesWifiNotify.WifiError -> wifiEvent.set(notify)
                    else -> Unit
                }
            }
        }
        val announcement = CompletableDeferred<AqcHotspotProtocol.HotspotCredentials>()
        pendingCredentials = announcement
        framing.reset()
        sdk.addOutDeviceListener(7108, listener)
        try {
            val hotspotStarted = SystemClock.elapsedRealtime()
            transfer = "A ativar o Wi-Fi local dos óculos…"
            modeSent = true
            syncStep("Comando BLE de hotspot") {
                sdk.glassesControl(command) { _, reply ->
                    val busy = HeyCyanSyncChecks.busyWork(reply.dataType, reply.errorCode, reply.workTypeIng)
                    if (busy != null) announcement.completeExceptionally(SyncFailure("Comando BLE de hotspot", "óculos ocupados"))
                }
            }
            val announced = try {
                withTimeoutOrNull(6_000) { announcement.await() }
            } catch (error: SyncFailure) {
                modeSent = false
                throw error
            }
            Log.i("CyanBridgeMedia", "hotspot_announcement_ms=${SystemClock.elapsedRealtime() - hotspotStarted} ble_announcement=${announced != null}")
            val credentials = announced ?: AqcHotspotProtocol.HotspotCredentials(
                AqcHotspotProtocol.hotspotSsid(device.name, device.address), AqcHotspotProtocol.HOTSPOT_PASSWORD,
            )
            val credentialSource = if (announced != null) "SSID e chave recebidos por BLE"
                else "sem anúncio BLE válido em 6 s · parâmetros derivados"
            val vpn = if (hotspot.vpnActive()) " · VPN Android ativa" else ""
            val summary = "$firmware · hotspot ${if (isC11) "2,4 GHz pedido" else "banda do firmware"} · $credentialSource$vpn"
            syncDiagnostic = summary
            transfer = "A ligar ao hotspot. Confirme no Android se for solicitado."
            return hotspot.use(credentials, ip::get, preferAqc, onDetail = {
                syncDiagnostic = "$summary\n$it"
                transfer = "A consultar os ficheiros dos óculos…"
            }) { source ->
                transfer = "A consultar os ficheiros dos óculos…"
                withContext(Dispatchers.IO) {
                    var lastProgress = 0L
                    var fileStarted = 0L
                    var indexed = emptyList<RemoteMedia>()
                    val imported = store.reconcile(device.address, source, onListed = { items ->
                        indexed = items
                        withContext(Dispatchers.Main.immediate) {
                            indexSnapshot = IndexSnapshot(items, SystemClock.elapsedRealtime())
                            onIndex(items)
                            available = items.map(RemoteMedia::name)
                        }
                    }, onCommitted = { file ->
                        val processingStarted = SystemClock.elapsedRealtime()
                        Log.i("CyanBridgeMedia", "file_transfer_and_commit_ms=${processingStarted - fileStarted} bytes=${file.length()}")
                        val normalized = runCatching { RecordingAudio.derivative(file) }.getOrNull()
                        Log.i("CyanBridgeMedia", "file_processing_ms=${SystemClock.elapsedRealtime() - processingStarted} ogg=${normalized != null}")
                        withContext(Dispatchers.Main.immediate) {
                            transferProgress = null
                            transfer = "Ficheiro guardado."
                            local = listOf(file) + local.filterNot { it == file }
                            onCommitted(file)
                        }
                    }, include = include) { name, copied, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (copied == 0L) fileStarted = now
                        if (copied == 0L || copied == total || now - lastProgress >= 250) {
                            lastProgress = now
                            withContext(Dispatchers.Main.immediate) {
                                transferProgress = if (total > 0) (copied.toDouble() / total).toFloat().coerceIn(0f, 1f) else null
                                transfer = if (total > 0) "A importar $name" else "$name · ${copied / 1024} KiB"
                            }
                        }
                    }
                    val complete = indexed.all { store.target(device.address, it).isFile }
                    if (complete) withContext(Dispatchers.Main.immediate) {
                        coveredCounts = MediaCounts(indexed.count { it.kind == MediaKind.PHOTO },
                            indexed.count { it.kind == MediaKind.VIDEO }, indexed.count { it.kind == MediaKind.AUDIO })
                        coveredAt = SystemClock.elapsedRealtime()
                    }
                    imported
                }
            }
        } finally {
            wifiEvent.get()?.let {
                syncDiagnostic += "\nEvento BLE de Wi-Fi ${it.code} · motivo ${it.reason ?: "—"}"
            }
            pendingCredentials = null
            announcement.cancel()
            sdk.removeOutDeviceListener(7108)
            if (modeSent) {
                transferExitAt = SystemClock.elapsedRealtime()
                runCatching { sdk.glassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE) { _, _ -> } }
            }
        }
    }

    private fun safeFirmware(version: String?): String =
        version?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,48}")) } ?: "desconhecido"

    private fun localFailureDetail(error: Exception): String = when (error.message) {
        "size" -> "tamanho inválido"
        "storage" -> "falha ao criar diretório"
        "incomplete" -> "ficheiro incompleto"
        "commit" -> "falha ao concluir gravação"
        else -> error.javaClass.simpleName
    }

    companion object {
        private val transferLock = Mutex()
    }
}
