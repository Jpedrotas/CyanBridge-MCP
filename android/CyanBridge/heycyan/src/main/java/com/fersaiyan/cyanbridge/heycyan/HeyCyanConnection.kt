package com.fersaiyan.cyanbridge.heycyan

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.oudmon.ble.base.bluetooth.BleAction
import com.oudmon.ble.base.bluetooth.BleBaseControl
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.QCBluetoothCallbackCloneReceiver
import com.oudmon.ble.base.communication.LargeDataHandler
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class NearbyGlasses(
    val address: String,
    val name: String,
    val type: Int = BluetoothDevice.DEVICE_TYPE_UNKNOWN,
    val bonded: Boolean = false,
    val rssi: Int? = null,
    val services: List<UUID> = emptyList(),
    val identification: List<String> = emptyList(),
)

/** Foreground BLE session. The user selects a device before any connection. */
@SuppressLint("MissingPermission")
internal class HeyCyanConnection(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var probing: Job? = null
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val found = mutableStateListOf<NearbyGlasses>()
    val devices: List<NearbyGlasses> get() = found

    var status by mutableStateOf("Procure os seus óculos com o Bluetooth ligado.")
        private set
    var diagnostics by mutableStateOf(false)
        private set
    var gattDetails by mutableStateOf<List<String>>(emptyList())
        private set
    var validatedDiagnostic by mutableStateOf<String?>(null)
        private set
    var scanning by mutableStateOf(false)
        private set
    var active by mutableStateOf(false)
        private set

    private var scanner: BluetoothLeScanner? = null
    private var manager: BleOperateManager? = null
    var connected by mutableStateOf(false)
        private set
    val media = MediaSession(context)
    private var sdkConnecting = false
    private var selectedAddress: String? = null
    private var retryTarget: NearbyGlasses? = null
    private var retriesRemaining = 0
    var keepReconnecting: () -> Boolean = { false }
    private val broadcasts = LocalBroadcastManager.getInstance(context)
    private val scanTimeout = Runnable { stopScan() }
    private val retry = Runnable { retryTarget?.let(::connectSelected) }
    private val connectionTimeout = Runnable {
        disconnectSdk()
        retryConnection()
    }

    private val receiver = object : QCBluetoothCallbackCloneReceiver() {
        override fun connectStatue(device: BluetoothDevice?, connected: Boolean) {
            if (connected || !sdkConnecting || (device != null && device.address != selectedAddress)) return
            retryConnection()
        }

        override fun onCharacteristicChange(address: String?, uuid: String?, data: ByteArray?) {
            if (connected && selectedAddress.equals(address, ignoreCase = true) && data != null &&
                uuid.equals(HeyCyanAdvertisement.notify.toString(), ignoreCase = true)
            ) media.packet(data)
        }

        override fun onServiceDiscovered() {
            if (!sdkConnecting || connected) return
            try {
                val gatt = selectedAddress?.let { BleBaseControl.getInstance(context).getGatt(it) }
                val services = gatt?.services.orEmpty()
                if (services.isEmpty()) {
                    disconnectSdk()
                    retryConnection("O SDK não conseguiu confirmar os serviços GATT da ligação.")
                    return
                }
                val report = GattInspection(services)
                if (report.problem != null) {
                    rejectGatt(report)
                    return
                }
                LargeDataHandler.getInstance().initEnable()
                manager?.isReady = true
                connected = true
                retryTarget?.let {
                    PermanentSharing(context).rememberDevice(it)
                    media.start(it)
                }
                retriesRemaining = 3
                main.removeCallbacks(connectionTimeout)
                status = "Ligação BLE de dados estabelecida · GATT HeyCyan validado."
            } catch (_: RuntimeException) {
                disconnectSdk()
                retryConnection()
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning || !hasPermissions()) return
            val record = result.scanRecord
            val device = result.device
            val name = record?.deviceName.nonBlank() ?: runCatching { device.name.nonBlank() }.getOrNull()
            val services = (record?.serviceUuids.orEmpty().map { it.uuid } +
                record?.serviceData.orEmpty().keys.map { it.uuid }).distinct()
            if (!diagnostics && !HeyCyanAdvertisement.matches(name, services)) return
            val identification = if (diagnostics) buildList {
                record?.manufacturerSpecificData?.let { data ->
                    repeat(data.size()) { index ->
                        val company = data.keyAt(index)
                        add("Fabricante 0x${company.toString(16)}: ${data.valueAt(index).hex()}")
                    }
                }
                record?.serviceData.orEmpty().forEach { (uuid, data) -> add("Dados $uuid: ${data.hex()}") }
                device.bluetoothClass?.let { add("Classe Bluetooth: 0x${it.deviceClass.toString(16)}") }
            } else emptyList()
            val previous = found.firstOrNull { it.address == device.address }
            merge(NearbyGlasses(device.address, name ?: previous?.name ?: "Sem nome",
                device.type, device.bondState == BluetoothDevice.BOND_BONDED, result.rssi,
                (previous?.services.orEmpty() + services).distinct(),
                (previous?.identification.orEmpty() + identification).distinct().takeLast(10)))
        }

        override fun onScanFailed(errorCode: Int) {
            if (!scanning) return
            stopScan()
            status = "Pesquisa Bluetooth indisponível (${errorCode})."
        }
    }

    fun hasPermissions(): Boolean =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun permissionDenied() {
        status = "Autorize os dispositivos próximos para procurar os óculos."
    }

    fun scan() = scan(diagnostic = false)

    fun scanDiagnostic() = scan(diagnostic = true)

    private fun scan(diagnostic: Boolean) {
        if (active) return
        stopScan()
        main.removeCallbacks(retry)
        retryTarget = null
        retriesRemaining = 0
        if (!hasPermissions()) {
            permissionDenied()
            return
        }
        try {
            diagnostics = diagnostic
            validatedDiagnostic = null
            gattDetails = emptyList()
            found.clear()
            adapter?.bondedDevices.orEmpty().forEach { device ->
                val name = device.name.nonBlank()
                if (diagnostics || HeyCyanAdvertisement.matches(name, emptyList())) {
                    val identity = if (diagnostics) buildList {
                        device.bluetoothClass?.let { add("Classe Bluetooth: 0x${it.deviceClass.toString(16)}") }
                        device.uuids.orEmpty().forEach { add("UUID do registo Android: $it") }
                    } else emptyList()
                    merge(NearbyGlasses(device.address, name ?: "Sem nome", device.type, bonded = true,
                        identification = identity))
                }
            }
            val availableScanner = adapter?.bluetoothLeScanner
            if (availableScanner == null) {
                status = "Ligue o Bluetooth para procurar anúncios BLE."
                return
            }
            scanner = availableScanner
            scanning = true
            status = if (diagnostics) "Diagnóstico: a procurar todos os anúncios BLE durante 30 segundos…"
                else "A procurar óculos HeyCyan durante 30 segundos…"
            availableScanner.startScan(null, ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
            main.postDelayed(scanTimeout, 30_000)
        } catch (_: RuntimeException) {
            stopScan()
            status = "Não foi possível iniciar a pesquisa Bluetooth."
        }
    }

    private fun merge(device: NearbyGlasses) {
        val index = found.indexOfFirst { it.address == device.address }
        if (index >= 0) found[index] = device else found.add(device)
    }

    private fun String?.nonBlank(): String? = this?.trim()?.takeIf(String::isNotEmpty)

    private fun ByteArray.hex(): String = take(64).joinToString(" ") { "%02X".format(it.toInt() and 0xff) } +
        if (size > 64) " …" else ""

    fun stopScan() {
        if (!scanning) return
        scanning = false
        main.removeCallbacks(scanTimeout)
        runCatching { scanner?.stopScan(scanCallback) }
        scanner = null
        status = when {
            diagnostics && found.isEmpty() -> "Nenhum anúncio BLE ou dispositivo emparelhado encontrado."
            diagnostics -> "Selecione um dispositivo para inspecionar os serviços GATT."
            found.isEmpty() -> "Nenhum HeyCyan encontrado. Experimente o diagnóstico BLE."
            else -> "Selecione os seus óculos."
        }
    }

    fun connect(device: NearbyGlasses) {
        if (active || found.none { it.address == device.address }) return
        if (diagnostics && validatedDiagnostic != device.address) return
        main.removeCallbacks(retry)
        retryTarget = device
        retriesRemaining = 0
        connectSelected(device)
    }

    fun restoreSelected() {
        if (active || !hasPermissions()) return
        val device = PermanentSharing(context).device() ?: return
        retryTarget = device
        retriesRemaining = 3
        connectSelected(device)
    }

    fun diagnose(device: NearbyGlasses) {
        if (active || !diagnostics || found.none { it.address == device.address }) return
        validatedDiagnostic = null
        inspect(device, diagnosticOnly = true)
    }

    private fun connectSelected(device: NearbyGlasses) = inspect(device, diagnosticOnly = false)

    private fun inspect(device: NearbyGlasses, diagnosticOnly: Boolean) {
        stopScan()
        if (!hasPermissions()) {
            disconnect()
            permissionDenied()
            return
        }
        active = true
        selectedAddress = device.address
        gattDetails = emptyList()
        status = "A verificar os serviços BLE de ${device.name}…"
        probing = scope.launch {
            try {
                val peripheral = checkNotNull(adapter).getRemoteDevice(device.address)
                val report = inspectHeyCyanGatt(context, peripheral)
                gattDetails = report.details
                if (diagnosticOnly) {
                    validatedDiagnostic = device.address.takeIf { report.problem == null }
                    clearConnection()
                    status = report.problem ?: "GATT compatível com o canal de dados HeyCyan."
                } else if (report.failure != null) {
                    retryConnection(report.failure)
                } else if (report.problem != null) {
                    rejectGatt(report)
                } else {
                    // Let the Android stack finish closing the inspection link before the vendor SDK opens its own.
                    delay(750)
                    val sdk = manager ?: initializeSdk().also { manager = it }
                    status = "GATT validado. A abrir o canal de dados de ${device.name}…"
                    main.postDelayed(connectionTimeout, 20_000)
                    sdkConnecting = true
                    sdk.connectDirectly(device.address)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: RuntimeException) {
                if (diagnosticOnly) {
                    clearConnection()
                    status = "Não foi possível inspecionar o GATT por BLE."
                } else {
                    disconnectSdk()
                    retryConnection()
                }
            }
        }
    }

    private fun rejectGatt(report: GattInspection) {
        main.removeCallbacks(retry)
        retryTarget = null
        clearConnection()
        disconnectSdk()
        gattDetails = report.details
        status = "${report.problem} Comandos HeyCyan bloqueados."
    }

    private fun retryConnection(reason: String? = null) {
        clearConnection()
        main.removeCallbacks(retry)
        if (retryTarget == null || (retriesRemaining == 0 && !keepReconnecting())) {
            retryTarget = null
            status = reason ?: "Ligação interrompida. Selecione os óculos para tentar novamente."
            return
        }
        val wait = when (retriesRemaining) { 3 -> 3_000L; 2 -> 10_000L; 1 -> 25_000L; else -> 60_000L }
        if (retriesRemaining > 0) retriesRemaining--
        status = "Ligação interrompida. A tentar restabelecer o Bluetooth…"
        main.postDelayed(retry, wait)
    }

    fun disconnect() {
        probing?.cancel()
        probing = null
        main.removeCallbacks(retry)
        retryTarget = null
        retriesRemaining = 0
        clearConnection()
        disconnectSdk()
        status = "Óculos desligados."
    }

    private fun disconnectSdk() {
        runCatching {
            manager?.setNeedConnect(false)
            manager?.disconnect()
        }
    }

    fun close() {
        stopScan()
        disconnect()
        broadcasts.unregisterReceiver(receiver)
        media.close()
        scope.cancel()
    }

    private fun initializeSdk(): BleOperateManager {
        val app = context.applicationContext as Application
        val sdk = BleOperateManager.getInstance(app)
        sdk.setApplication(app)
        sdk.init()
        sdk.setNeedConnect(false)
        BleBaseControl.getInstance(app).setmContext(app)
        broadcasts.registerReceiver(receiver, BleAction.getIntentFilter())
        return sdk
    }

    private fun clearConnection() {
        main.removeCallbacks(connectionTimeout)
        media.stop()
        active = false
        connected = false
        selectedAddress = null
        sdkConnecting = false
        manager?.isReady = false
    }
}
