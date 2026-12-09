package com.fersaiyan.cyanbridge.heycyan

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private lateinit var glasses: HeyCyanConnection
    private val requestBluetooth = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (glasses.hasPermissions()) glasses.scan() else glasses.permissionDenied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        glasses = HeyCyanConnection(this)
        setContent {
            MaterialTheme {
                Scaffold { insets ->
                    Column(
                        Modifier.fillMaxSize().padding(insets).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("CyanBridge HeyCyan", style = MaterialTheme.typography.headlineSmall)
                        Text(glasses.status)
                        Button(
                            enabled = !glasses.active && !glasses.scanning,
                            onClick = {
                                if (glasses.hasPermissions()) glasses.scan() else requestBluetooth.launch(
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_SCAN,
                                        Manifest.permission.BLUETOOTH_CONNECT,
                                    ),
                                )
                            },
                        ) { Text("Procurar óculos HeyCyan") }
                        if (glasses.active) {
                            Button(onClick = glasses::disconnect) { Text("Desligar") }
                        } else {
                            LazyColumn {
                                items(glasses.devices, key = { it.address }) { device ->
                                    Button(onClick = { glasses.connect(device) }) { Text(device.name) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        glasses.stopScan()
        if (glasses.active) glasses.disconnect()
        super.onStop()
    }

    override fun onDestroy() {
        glasses.close()
        super.onDestroy()
    }
}
