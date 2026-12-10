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
import java.io.IOException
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
            waiter.completeExceptionally(TransferError("firmware_requer_ativacao"))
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
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            val stage = (error as? TransferError)?.stage ?: "transferencia"
                            transfer = "Sincronização interrompida ($stage)."
                            Log.w("HeyCyanMedia", "Falha na etapa $stage: ${error.javaClass.simpleName}")
                            nextAttempt = SystemClock.elapsedRealtime() + 30_000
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
        val ip = java.util.concurrent.atomic.AtomicReference<String?>()
        val listener = object : GlassesDeviceNotifyListener() {
            override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
                val notify = GlassesWifiNotify.parse(response.loadData)
                if (notify is GlassesWifiNotify.GlassesIp) ip.set(notify.ip)
            }
        }
        val announcement = CompletableDeferred<AqcHotspotProtocol.HotspotCredentials>()
        pendingCredentials = announcement
        framing.reset()
        sdk.addOutDeviceListener(7108, listener)
        try {
            transfer = "A ativar o Wi-Fi local dos óculos…"
            modeSent = true
            sdk.glassesControl(AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT) { _, reply ->
                if (HeyCyanSyncChecks.busyWork(reply.dataType, reply.errorCode, reply.workTypeIng) != null) {
                    announcement.completeExceptionally(TransferError("oculos_ocupados"))
                }
            }
            val credentials = try {
                withTimeoutOrNull(3_000) { announcement.await() }
            } catch (error: TransferError) {
                modeSent = false
                throw error
            } ?: AqcHotspotProtocol.HotspotCredentials(
                AqcHotspotProtocol.hotspotSsid(device.name, device.address), AqcHotspotProtocol.HOTSPOT_PASSWORD,
            )
            transfer = "A ligar ao hotspot. Confirme no Android se for solicitado."
            return try {
                hotspot.use(credentials, ip::get) { source ->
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
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                throw TransferError("wifi_tempo_esgotado")
            } catch (error: IOException) {
                val stage = error.message?.takeIf { it in knownStages } ?: "leitura_local"
                throw TransferError(stage)
            }
        } finally {
            pendingCredentials = null
            announcement.cancel()
            sdk.removeOutDeviceListener(7108)
            if (modeSent) runCatching { sdk.glassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE) { _, _ -> } }
        }
    }

    private class TransferError(val stage: String) : IOException(stage)

    companion object {
        private val transferLock = Mutex()
        private val knownStages = setOf(
            "wifi_lost", "wifi_unavailable", "media_index", "media_index_size", "redirect", "file_http",
            "unframed_file", "size", "storage", "incomplete", "commit",
        )
    }
}
