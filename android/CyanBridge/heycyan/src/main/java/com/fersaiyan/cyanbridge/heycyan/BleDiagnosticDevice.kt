package com.fersaiyan.cyanbridge.heycyan

import android.bluetooth.BluetoothDevice
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

@Composable
internal fun BleDiagnosticDevice(device: NearbyGlasses, onInspect: () -> Unit) {
    val type = when (device.type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> "Bluetooth clássico"
        BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "Clássico e BLE"
        else -> "Tipo desconhecido"
    }
    Text(device.name)
    Text("${device.address} · $type" + if (device.bonded) " · Emparelhado" else "")
    Text(device.rssi?.let { "Anúncio BLE · RSSI $it dBm" } ?: "Sem anúncio BLE observado")
    if (device.services.isEmpty()) Text("Sem UUID de serviço anunciado")
    else device.services.forEach { Text("UUID anunciado: $it") }
    device.identification.forEach { Text(it) }
    TextButton(onClick = onInspect) { Text("Inspecionar GATT por BLE") }
}
