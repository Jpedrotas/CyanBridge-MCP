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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class MediaCounts(val photos: Int, val videos: Int, val audio: Int)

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
    var transfer by mutableStateOf("Sincronização automática desativada.")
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
            val listenerId = "heycyan-local-" + SystemClock.elapsedRealtimeNanos()
            val sessionJob = coroutineContext[Job]
            val captureListener = object : GlassesDeviceNotifyListener() {
                override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
                    if (response.loadData.getOrNull(6) == 2.toByte()) {
                        val observed = SystemClock.elapsedRealtime()
                        Log.i("CyanBridgeMedia", "capture_ble_hint_elapsed_ms=$observed")
                        photoHint.trySend(observed)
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
            var lastImported: MediaCounts? = null
            var lastSuccessful = 0L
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
                    if (now >= nextBattery) {
                        sdk.syncBattery()
                        nextBattery = now + 30_000
                    }
                    val current = readCounts(sdk)
                    counts = current
                    val hasMedia = current != null && (current.photos > 0 || current.videos > 0 || current.audio > 0)
                    val shouldImport = automatic && now >= nextAttempt &&
                        (captureAt != null || (hasMedia && (current != lastImported || now - lastSuccessful >= 120_000L)))
                    if (manual || shouldImport) {
                        syncing = true
                        val started = SystemClock.elapsedRealtime()
                        try {
                            val count = transferLock.withLock { import(device, sdk) }
                            val completed = SystemClock.elapsedRealtime()
                            Log.i("CyanBridgeMedia", "import_elapsed_ms=${completed - started} new_items=$count" +
                                (captureAt?.let { " ble_hint_to_import_end_ms=${completed - it}" } ?: ""))
                            transfer = "$count ficheiros novos guardados."
                            lastImported = current
                            lastSuccessful = SystemClock.elapsedRealtime()
                            nextAttempt = 0L
                            consecutiveFailures = 0
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            val failure = error as? SyncFailure
                            val stage = failure?.stage ?: "Armazenamento local"
                            val detail = failure?.detail ?: localFailureDetail(error)
                            val seconds = (30 shl consecutiveFailures.coerceAtMost(3)).coerceAtMost(180)
                            consecutiveFailures++
                            transfer = "Sincronização interrompida · $stage · $detail."
                            Log.w("HeyCyanMedia", "$stage · $detail")
                            nextAttempt = SystemClock.elapsedRealtime() + seconds * 1_000L
                            if (automatic) transfer += " Nova tentativa automática em $seconds s."
                        } finally {
                            syncing = false
                            if (isActive) local = withContext(Dispatchers.IO) { store.entries() }
                        }
                    }
                    manual = false
                    captureAt = null
                    withTimeoutOrNull(5_000) {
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
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private suspend fun readCounts(sdk: LargeDataHandler): MediaCounts? {
        val result = CompletableDeferred<MediaCounts?>()
        sdk.glassesControl(byteArrayOf(0x02, 0x04)) { _, reply ->
            result.complete(if (reply.dataType == 4) MediaCounts(reply.imageCount, reply.videoCount, reply.recordCount) else null)
        }
        return withTimeoutOrNull(1_500) { result.await() }
    }

    private suspend fun import(device: NearbyGlasses, sdk: LargeDataHandler): Int {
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
            val credentials = announced ?: AqcHotspotProtocol.HotspotCredentials(
                AqcHotspotProtocol.hotspotSsid(device.name, device.address), AqcHotspotProtocol.HOTSPOT_PASSWORD,
            )
            val credentialSource = if (announced != null) "SSID e chave recebidos por BLE"
                else "sem anúncio BLE válido em 6 s · parâmetros derivados"
            val summary = "$firmware · hotspot ${if (isC11) "2,4 GHz pedido" else "banda do firmware"} · $credentialSource"
            syncDiagnostic = summary
            transfer = "A ligar ao hotspot. Confirme no Android se for solicitado."
            return hotspot.use(credentials, ip::get, preferAqc, onDetail = {
                syncDiagnostic = "$summary\n$it"
                transfer = "A consultar os ficheiros dos óculos…"
            }) { source ->
                transfer = "A consultar os ficheiros dos óculos…"
                withContext(Dispatchers.IO) {
                    var lastProgress = 0L
                    store.reconcile(device.address, source, onListed = { items ->
                        withContext(Dispatchers.Main.immediate) { available = items.map(RemoteMedia::name) }
                    }, onCommitted = { file ->
                        withContext(Dispatchers.Main.immediate) { onCommitted(file) }
                    }) { name, copied, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (copied == 0L || now - lastProgress >= 250) {
                            lastProgress = now
                            withContext(Dispatchers.Main.immediate) {
                                transfer = if (total > 0) "$name · ${100 * copied / total}%"
                                else "$name · ${copied / 1024} KiB"
                            }
                        }
                    }
                }
            }
        } finally {
            wifiEvent.get()?.let {
                syncDiagnostic += "\nEvento BLE de Wi-Fi ${it.code} · motivo ${it.reason ?: "—"}"
            }
            pendingCredentials = null
            announcement.cancel()
            sdk.removeOutDeviceListener(7108)
            if (modeSent) runCatching { sdk.glassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE) { _, _ -> } }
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
