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

internal data class NearbyGlasses(val address: String, val name: String)

/** Foreground BLE session. The user selects a device before any connection. */
@SuppressLint("MissingPermission")
internal class HeyCyanConnection(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val found = mutableStateListOf<NearbyGlasses>()
    val devices: List<NearbyGlasses> get() = found

    var status by mutableStateOf("Procure os seus óculos com o Bluetooth ligado.")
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
            if (connected || !active || (device != null && device.address != selectedAddress)) return
            retryConnection()
        }

        override fun onCharacteristicChange(address: String?, uuid: String?, data: ByteArray?) {
            if (connected && selectedAddress.equals(address, ignoreCase = true) && data != null &&
                uuid.equals("de5bf729-d711-4e47-af26-65e3012a5dc7", ignoreCase = true)
            ) media.packet(data)
        }

        override fun onServiceDiscovered() {
            if (!active || connected) return
            try {
                LargeDataHandler.getInstance().initEnable()
                manager?.isReady = true
                connected = true
                retryTarget?.let(media::start)
                retriesRemaining = 3
                main.removeCallbacks(connectionTimeout)
                status = "Ligação Bluetooth estabelecida."
            } catch (_: RuntimeException) {
                disconnectSdk()
                retryConnection()
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            val record = result.scanRecord
            val name = record?.deviceName?.trim()?.takeIf(String::isNotEmpty)
            val services = record?.serviceUuids.orEmpty().map { it.uuid }
            if (!HeyCyanAdvertisement.matches(name, services)) return
            val address = result.device.address
            if (found.none { it.address == address }) {
                found.add(NearbyGlasses(address, name ?: "HeyCyan (${address.takeLast(5)})"))
            }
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

    fun scan() {
        if (scanning || active) return
        main.removeCallbacks(retry)
        retryTarget = null
        retriesRemaining = 0
        if (!hasPermissions()) {
            permissionDenied()
            return
        }
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            val availableScanner = adapter?.bluetoothLeScanner
            if (availableScanner == null) {
                status = "Ligue o Bluetooth para procurar os óculos."
                return
            }
            found.clear()
            scanner = availableScanner
            scanning = true
            status = "A procurar óculos HeyCyan…"
            availableScanner.startScan(scanCallback)
            main.postDelayed(scanTimeout, 12_000)
        } catch (_: RuntimeException) {
            stopScan()
            status = "Não foi possível iniciar a pesquisa Bluetooth."
        }
    }

    fun stopScan() {
        if (!scanning) return
        scanning = false
        main.removeCallbacks(scanTimeout)
        runCatching { scanner?.stopScan(scanCallback) }
        scanner = null
        status = if (found.isEmpty()) "Nenhum HeyCyan encontrado." else "Selecione os seus óculos."
    }

    fun connect(device: NearbyGlasses) {
        if (active || device !in found) return
        main.removeCallbacks(retry)
        retryTarget = device
        PermanentSharing(context).rememberDevice(device)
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

    private fun connectSelected(device: NearbyGlasses) {
        stopScan()
        if (!hasPermissions()) {
            disconnect()
            permissionDenied()
            return
        }
        try {
            val sdk = manager ?: initializeSdk().also { manager = it }
            selectedAddress = device.address
            active = true
            status = "A ligar a ${device.name}…"
            main.postDelayed(connectionTimeout, 20_000)
            sdk.connectDirectly(device.address)
        } catch (_: RuntimeException) {
            disconnectSdk()
            retryConnection()
        }
    }

    private fun retryConnection() {
        clearConnection()
        main.removeCallbacks(retry)
        if (retryTarget == null || (retriesRemaining == 0 && !keepReconnecting())) {
            retryTarget = null
            status = "Ligação interrompida. Selecione os óculos para tentar novamente."
            return
        }
        val wait = when (retriesRemaining) { 3 -> 3_000L; 2 -> 10_000L; 1 -> 25_000L; else -> 60_000L }
        if (retriesRemaining > 0) retriesRemaining--
        status = "Ligação interrompida. A tentar restabelecer o Bluetooth…"
        main.postDelayed(retry, wait)
    }

    fun disconnect() {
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
        manager?.isReady = false
    }
}
