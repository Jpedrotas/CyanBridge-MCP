package com.fersaiyan.cyanbridge.heycyan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal data class GattInspection(val services: List<BluetoothGattService>, val failure: String? = null) {
    val problem: String?
        get() = failure ?: HeyCyanAdvertisement.gattProblem(
            services.firstOrNull { it.uuid == HeyCyanAdvertisement.service }?.characteristics?.associate {
                it.uuid to HeyCyanAdvertisement.Characteristic(it.properties, it.getDescriptor(CCCD) != null)
            },
        )

    val details: List<String>
        get() = services.flatMap { service ->
            listOf(service.uuid.toString()) + service.characteristics.map {
                "  ${it.uuid} · propriedades 0x${it.properties.toString(16)}"
            }
        }

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}

/** Inspect the peripheral over BLE without a vendor SDK, characteristic writes, or subscription. */
@SuppressLint("MissingPermission")
internal suspend fun inspectHeyCyanGatt(context: Context, device: BluetoothDevice): GattInspection {
    val report = CompletableDeferred<GattInspection>()
    val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when {
                status != BluetoothGatt.GATT_SUCCESS ->
                    report.complete(GattInspection(emptyList(), "Ligação BLE falhou (GATT $status)."))
                newState == BluetoothProfile.STATE_DISCONNECTED ->
                    report.complete(GattInspection(emptyList(), "A ligação BLE foi interrompida."))
                newState == BluetoothProfile.STATE_CONNECTED && !gatt.discoverServices() ->
                    report.complete(GattInspection(emptyList(), "Não foi possível iniciar a descoberta GATT."))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            report.complete(
                when {
                    status != BluetoothGatt.GATT_SUCCESS ->
                        GattInspection(emptyList(), "Descoberta de serviços falhou (GATT $status).")
                    gatt.services.isEmpty() ->
                        GattInspection(emptyList(), "Ligação BLE aberta, mas a pesquisa GATT não devolveu serviços.")
                    else -> GattInspection(gatt.services.toList())
                },
            )
        }
    }
    val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        ?: return GattInspection(emptyList(), "Não foi possível abrir uma ligação BLE.")
    return try {
        withTimeoutOrNull(12_000) { report.await() }
            ?: GattInspection(emptyList(), "Sem resposta GATT por BLE. Confirme se os óculos estão em modo de descoberta.")
    } finally {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }
}
