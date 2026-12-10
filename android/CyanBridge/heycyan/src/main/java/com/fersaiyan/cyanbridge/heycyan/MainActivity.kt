package com.fersaiyan.cyanbridge.heycyan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var message by mutableStateOf("Ligue o Bluetooth para procurar os seus óculos.")
    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (hasDevicePermissions()) startSession() else {
            message = "Autorize o Bluetooth e o Wi-Fi local para usar os óculos."
        }
    }

    override fun onResume() {
        super.onResume()
        GlassesService.current?.glasses?.media?.refreshLocal()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (GlassesService.current == null && PermanentSharing(this).enabled) startSession("restore")
        setContent {
            val service = GlassesService.current
            val glasses = service?.glasses
            var savedFiles by remember { mutableStateOf(emptyList<File>()) }
            LaunchedEffect(service) {
                if (service == null) savedFiles = withContext(Dispatchers.IO) {
                    LocalMediaStore(File(noBackupFilesDir, "glasses-media")).entries()
                }
            }
            MaterialTheme {
                Scaffold { insets ->
                    LazyColumn(
                        Modifier.fillMaxSize().padding(insets).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item {
                            Text("CyanBridge HeyCyan", style = MaterialTheme.typography.headlineSmall)
                            Text(glasses?.status ?: message)
                        }
                        if (glasses == null) {
                            item {
                                Button(onClick = ::startOrRequestPermissions) { Text("Procurar óculos HeyCyan") }
                            }
                        } else {
                            item {
                                Button(onClick = { startService(Intent(this@MainActivity, GlassesService::class.java).setAction("stop")) }) {
                                    Text("Terminar sessão")
                                }
                            }
                            if (!glasses.active) {
                                item {
                                    Button(enabled = !glasses.scanning, onClick = glasses::scan) { Text("Procurar novamente") }
                                    TextButton(onClick = glasses::scanDiagnostic) { Text("Diagnóstico BLE sem filtros") }
                                    if (glasses.scanning) TextButton(onClick = glasses::stopScan) { Text("Parar pesquisa") }
                                    if (glasses.diagnostics) Text("Emparelhamento de áudio não confirma compatibilidade BLE. O diagnóstico só lista serviços e características.")
                                }
                                items(glasses.devices, key = { it.address }) { device ->
                                    if (glasses.diagnostics) {
                                        BleDiagnosticDevice(device, onInspect = { glasses.diagnose(device) })
                                        if (glasses.validatedDiagnostic == device.address) {
                                            Button(onClick = { glasses.connect(device) }) { Text("Ligar dados HeyCyan") }
                                        }
                                    } else {
                                        Button(onClick = { glasses.connect(device) }) { Text(device.name) }
                                        if (device.bonded && device.rssi == null) Text("Emparelhado no Android · sem anúncio BLE observado")
                                    }
                                }
                            } else if (!glasses.connected) {
                                item { TextButton(onClick = glasses::disconnect) { Text("Cancelar ligação BLE") } }
                            }
                            if (glasses.gattDetails.isNotEmpty() && (glasses.diagnostics || !glasses.active)) {
                                item { Text("Serviços e características GATT") }
                                items(glasses.gattDetails) { line -> Text(line) }
                            }
                            if (glasses.connected) {
                                val media = glasses.media
                                item {
                                    Text(media.battery?.let { "Bateria: $it%" } ?: "Bateria indisponível")
                                    val counts = media.counts
                                    if (counts != null) {
                                        Text("Nos óculos: ${counts.photos} fotos, ${counts.videos} vídeos, ${counts.audio} gravações")
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Switch(checked = media.automatic, onCheckedChange = media::setAutomaticSync)
                                        Text("Sincronização automática")
                                    }
                                    Button(onClick = media::request) { Text("Sincronizar agora") }
                                    val disconnectScope = androidx.compose.runtime.rememberCoroutineScope()
                                    TextButton(onClick = {
                                        disconnectScope.launch {
                                            media.stopRecordingBeforeDisconnect()
                                            glasses.disconnect()
                                        }
                                    }) { Text("Desligar BLE") }
                                    if (service.mcp.mode != DeviceMcpMode.PRIVATE) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Switch(checked = media.capture.enabled, onCheckedChange = media.capture::allow)
                                            Text("Captura por voz")
                                        }
                                        if (media.capture.enabled) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Switch(checked = media.capture.autoShareRecordings,
                                                onCheckedChange = media.capture::allowRecordingSharing)
                                            Text("Autorizar áudio e vídeo desta sessão criados por voz")
                                        }
                                    }
                                    if (media.clockStatus.isNotEmpty()) Text(media.clockStatus)
                                    Text(media.capture.description)
                                    if (media.capture.canStop) {
                                        var duration by androidx.compose.runtime.remember { mutableStateOf<Long?>(null) }
                                        androidx.compose.runtime.LaunchedEffect(media.capture.canStop) {
                                            while (true) {
                                                duration = media.capture.durationMs()
                                                kotlinx.coroutines.delay(1_000)
                                            }
                                        }
                                        duration?.let { Text("Duração: ${it / 1_000} s") }
                                        Button(onClick = media.capture::stopLocally) { Text("Parar gravação") }
                                    }
                                    Text(media.transfer)
                                    if (media.syncing) {
                                        val progress = media.transferProgress
                                        if (progress == null) androidx.compose.material3.LinearProgressIndicator()
                                        else androidx.compose.material3.LinearProgressIndicator(progress = { progress })
                                    }
                                    if (media.syncDiagnostic.isNotEmpty()) {
                                        var showDetails by remember { mutableStateOf(false) }
                                        TextButton(onClick = { showDetails = !showDetails }) {
                                            Text(if (showDetails) "Ocultar diagnóstico Wi-Fi" else "Diagnóstico Wi-Fi")
                                        }
                                        if (showDetails) Text(media.syncDiagnostic)
                                    }
                                }
                                if (media.available.isNotEmpty()) item { Text("Disponíveis nos óculos") }
                                items(media.available) { name -> Text(name) }
                            }
                        }
                        val local = glasses?.media?.local ?: savedFiles
                        if (glasses != null && applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) item {
                            TextButton(onClick = glasses.media::addTestPhoto) { Text("Adicionar imagem de teste") }
                        }
                        if (local.isNotEmpty()) item { Text("Guardados no Android") }
                        items(local) { file -> Text(file.name) }
                        item {
                            PixelMcpPanel(
                                session = service?.mcp,
                                files = local,
                                onStart = { startSession("mcp") },
                            )
                        }
                        if (service?.mcp?.mode == DeviceMcpMode.MANUAL) item {
                            McpSharePanel(
                                local,
                                PhoneSnapshot(
                                    connected = glasses?.connected == true,
                                    battery = glasses?.media?.battery,
                                    automatic = glasses?.media?.automatic == true,
                                    syncing = glasses?.media?.syncing == true,
                                    localCount = local.size,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun devicePermissions(): List<String> = listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION,
    )

    private fun hasDevicePermissions(): Boolean =
        devicePermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun startOrRequestPermissions() {
        val permissions = devicePermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startSession() else requestPermissions.launch(missing.toTypedArray())
    }

    private fun startSession(action: String? = null) {
        try {
            startForegroundService(Intent(this, GlassesService::class.java).setAction(action))
        } catch (_: IllegalStateException) {
            message = "Abra a aplicação para iniciar a sessão dos óculos."
        } catch (_: SecurityException) {
            message = "Autorize o Bluetooth e o Wi-Fi local para usar os óculos."
        }
    }
}
