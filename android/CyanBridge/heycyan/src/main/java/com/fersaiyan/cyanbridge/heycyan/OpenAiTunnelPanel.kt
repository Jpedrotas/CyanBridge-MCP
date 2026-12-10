package com.fersaiyan.cyanbridge.heycyan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun OpenAiTunnelPanel(session: DeviceMcpSession) {
    val tunnel = session.tunnel
    var editing by remember { mutableStateOf(false) }
    var connectDiagnostic by remember { mutableStateOf<Boolean?>(null) }
    var id by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    val mayShare = session.mode != DeviceMcpMode.PRIVATE
    Text("Secure MCP Tunnel")
    Text(tunnel.state)
    Text(if (tunnel.mcpAvailable) "Endpoint MCP do túnel disponível" else "Endpoint MCP do túnel fechado")
    if (tunnel.reconnects > 0) Text("Reconexões: ${tunnel.reconnects}")
    if (tunnel.testResult.isNotEmpty()) Text(tunnel.testResult)

    TextButton(onClick = { editing = true }, enabled = !tunnel.active) { Text("Configurar túnel") }
    if (tunnel.active) {
        Button(onClick = session::disarmTunnel) { Text("Desligar túnel") }
    } else {
        Button(onClick = { connectDiagnostic = false }, enabled = tunnel.configured && mayShare) {
            Text("Ligar à OpenAI")
        }
        TextButton(onClick = { connectDiagnostic = true }, enabled = tunnel.configured && mayShare) {
            Text("Ligar só com imagem de diagnóstico")
        }
    }
    TextButton(onClick = tunnel::test, enabled = mayShare) { Text("Testar ligação local com imagem sintética") }

    if (editing) AlertDialog(
        onDismissRequest = { editing = false; key = ""; id = "" },
        title = { Text("Configurar túnel OpenAI") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(id, { id = it }, label = { Text("Tunnel ID") }, singleLine = true)
                OutlinedTextField(
                    key, { key = it }, label = { Text("Runtime API Key") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Text("Usa apenas uma chave de execução com acesso ao túnel.")
                if (tunnel.configured) TextButton(onClick = {
                    session.disarmTunnel()
                    tunnel.forget()
                    editing = false
                    key = ""
                    id = ""
                }) { Text("Apagar configuração guardada") }
            }
        },
        confirmButton = { TextButton(
            enabled = id.isNotBlank() && key.isNotBlank(),
            onClick = {
                session.disarmTunnel()
                tunnel.save(id, key)
                editing = false
                key = ""
                id = ""
            },
        ) { Text("Guardar") } },
        dismissButton = { TextButton(onClick = {
            editing = false; key = ""; id = ""
        }) { Text("Cancelar") } },
    )

    connectDiagnostic?.let { diagnostic ->
        AlertDialog(
            onDismissRequest = { connectDiagnostic = null },
            title = { Text("Autorizar ligação à OpenAI") },
            text = { Text(if (diagnostic) {
                "Este túnel só pode devolver o PNG sintético."
            } else {
                "Os clientes autorizados no túnel podem pedir os ficheiros aprovados nesta sessão."
            }) },
            confirmButton = { TextButton(onClick = {
                connectDiagnostic = null
                session.connectTunnel(diagnostic)
            }, enabled = mayShare) { Text("Ligar") } },
            dismissButton = { TextButton(onClick = { connectDiagnostic = null }) { Text("Cancelar") } },
        )
    }
}
