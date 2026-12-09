package com.fersaiyan.cyanbridge.heycyan

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
internal class HeyCyanConnection(private val activity: Activity) {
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
    private var connected = false
    private var selectedAddress: String? = null
    private val broadcasts = LocalBroadcastManager.getInstance(activity)
    private val scanTimeout = Runnable { stopScan() }
    private val connectionTimeout = Runnable {
        disconnect()
        status = "A ligação demorou demasiado. Tente novamente."
    }

    private val receiver = object : QCBluetoothCallbackCloneReceiver() {
        override fun connectStatue(device: BluetoothDevice?, connected: Boolean) {
            if (connected || !active || (device != null && device.address != selectedAddress)) return
            clearConnection()
            status = "Óculos desligados."
        }

        override fun onServiceDiscovered() {
            if (!active || connected) return
            try {
                LargeDataHandler.getInstance().initEnable()
                manager?.isReady = true
                connected = true
                main.removeCallbacks(connectionTimeout)
                status = "Ligação Bluetooth estabelecida."
            } catch (_: RuntimeException) {
                disconnect()
                status = "Os serviços Bluetooth dos óculos não ficaram disponíveis."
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
        activity.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun permissionDenied() {
        status = "Autorize os dispositivos próximos para procurar os óculos."
    }

    fun scan() {
        if (scanning || active) return
        if (!hasPermissions()) {
            permissionDenied()
            return
        }
        try {
            val adapter = activity.getSystemService(BluetoothManager::class.java)?.adapter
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
        stopScan()
        if (!hasPermissions()) {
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
            disconnect()
            status = "Não foi possível ligar aos óculos."
        }
    }

    fun disconnect() {
        clearConnection()
        runCatching {
            manager?.setNeedConnect(false)
            manager?.disconnect()
        }
        status = "Óculos desligados."
    }

    fun close() {
        stopScan()
        disconnect()
        broadcasts.unregisterReceiver(receiver)
    }

    private fun initializeSdk(): BleOperateManager {
        val app = activity.application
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
        active = false
        connected = false
        selectedAddress = null
        manager?.isReady = false
    }
}
