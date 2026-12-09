package com.fersaiyan.cyanbridge.heycyan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun McpSharePanel(files: List<File>, snapshot: PhoneSnapshot) {
    var open by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<File?>(null) }
    var origin by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Button(onClick = { selected = null; open = true }, enabled = !sending) { Text("Partilhar com CyanBridge-MCP") }
    result?.let { Text(it) }

    if (open) AlertDialog(
        onDismissRequest = { open = false; token = "" },
        title = { Text("Partilha manual por HTTPS") },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(origin, { origin = it }, label = { Text("Endereço HTTPS do servidor") }, singleLine = true)
                OutlinedTextField(fingerprint, { fingerprint = it }, label = { Text("SHA-256 do certificado") }, singleLine = true)
                OutlinedTextField(
                    token, { token = it }, label = { Text("Token do telefone") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                )
                TextButton(onClick = { selected = null }) {
                    Text(if (selected == null) "✓ Apenas estado e bateria" else "Apenas estado e bateria")
                }
                LazyColumn(Modifier.heightIn(max = 180.dp)) {
                    items(files, key = { it.path }) { file ->
                        TextButton(onClick = { selected = file }) {
                            Text(if (selected == file) "✓ ${file.name}" else file.name)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = origin.isNotBlank() && fingerprint.isNotBlank() && token.isNotBlank(),
                onClick = {
                    val file = selected
                    val destination = origin
                    val cert = fingerprint
                    val authorization = token
                    token = ""
                    open = false
                    sending = true
                    result = "A enviar…"
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val client = PhoneMcpClient(destination, authorization, cert)
                                if (file != null) {
                                    check(file in files)
                                    client.share(file)
                                } else client.status(snapshot)
                            }
                            result = "Partilha concluída."
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            result = "A partilha falhou. Verifique o endereço, o certificado, o token e o tamanho."
                        } finally {
                            sending = false
                        }
                    }
                },
            ) { Text("Enviar agora") }
        },
        dismissButton = { TextButton(onClick = { open = false; token = "" }) { Text("Cancelar") } },
    )
}
