package com.fersaiyan.cyanbridge.heycyan

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File

@Composable
internal fun PixelMcpPanel(session: DeviceMcpSession?, files: List<File>, onStart: () -> Unit) {
    val context = LocalContext.current
    var assistedConsent by remember { mutableStateOf(false) }
    var permanentConsent by remember { mutableStateOf(false) }
    var startAtBoot by remember { mutableStateOf(false) }
    var choose by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<File?>(null) }
    var message by remember { mutableStateOf("") }

    Text("CyanBridge-MCP no Pixel")
    if (session == null) {
        Text("Modo privado")
        Button(onClick = onStart) { Text("Abrir opções de partilha") }
        return
    }
    when (session.mode) {
        DeviceMcpMode.PRIVATE -> Text("Modo privado")
        DeviceMcpMode.MANUAL -> Text("Partilha manual")
        DeviceMcpMode.ASSISTED -> Text("Sessão assistida")
        DeviceMcpMode.PERMANENT -> Text("Autorização permanente")
    }
    if (session.mode == DeviceMcpMode.PRIVATE) {
        Button(onClick = { session.start(DeviceMcpMode.MANUAL) }) { Text("Iniciar partilha manual") }
        Button(onClick = { assistedConsent = true }) { Text("Iniciar sessão assistida") }
        Button(onClick = { permanentConsent = true }) { Text("Ativar autorização permanente") }
        if (session.message.isNotEmpty()) Text(session.message)
    } else {
        session.endpoint?.let { Text(it) }
        Text(if (session.internet) "Internet do Android disponível." else "Android sem Internet validada.")
        Text(session.message)
        Text(session.authorizationStatus)
        TextButton(onClick = {
            val token = session.token ?: return@TextButton
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clip = ClipData.newPlainText("Token MCP local", token)
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            clipboard.setPrimaryClip(clip)
            message = "Token de sessão copiado."
        }) { Text("Copiar token local") }
        Button(onClick = { choose = true }, enabled = files.isNotEmpty()) { Text("Selecionar ficheiro") }
        Button(onClick = {
            session.stop()
            choose = false
            selected = null
            message = ""
        }) { Text("Terminar partilha") }
    }

    OpenAiTunnelPanel(session)
    if (message.isNotEmpty()) Text(message)
    if (permanentConsent) AlertDialog(
        onDismissRequest = { permanentConsent = false },
        title = { Text("Autorizar permanentemente") },
        text = {
            Column {
                Text("As novas fotografias importadas e os ficheiros autorizados neste modo ficam disponíveis até terminares a partilha. Se ligares o túnel normal, a app pode voltar a ligá-lo automaticamente. Os ficheiros só são enviados quando um cliente autorizado os pede.")
                Row {
                    Checkbox(checked = startAtBoot, onCheckedChange = { startAtBoot = it })
                    Text("Retomar após reiniciar o Android")
                }
            }
        },
        confirmButton = { TextButton(onClick = {
            permanentConsent = false
            session.enablePermanent(startAtBoot)
        }) { Text("Autorizar") } },
        dismissButton = { TextButton(onClick = { permanentConsent = false }) { Text("Cancelar") } },
    )
    if (assistedConsent) AlertDialog(
        onDismissRequest = { assistedConsent = false },
        title = { Text("Autorizar novas fotografias") },
        text = { Text("As fotografias importadas durante os próximos 30 minutos ficam disponíveis para o cliente MCP local autorizado.") },
        confirmButton = { TextButton(onClick = {
            assistedConsent = false
            session.start(DeviceMcpMode.ASSISTED)
        }) { Text("Autorizar") } },
        dismissButton = { TextButton(onClick = { assistedConsent = false }) { Text("Cancelar") } },
    )
    if (choose && session.mode != DeviceMcpMode.PRIVATE) AlertDialog(
        onDismissRequest = { choose = false },
        title = { Text("Selecionar ficheiro") },
        text = { LazyColumn(Modifier.heightIn(max = 300.dp)) {
            items(files, key = { it.path }) { file ->
                TextButton(onClick = { selected = file; choose = false }) { Text(file.name) }
            }
        } },
        confirmButton = { TextButton(onClick = { choose = false }) { Text("Fechar") } },
    )
    val file = selected
    if (file != null && session.mode != DeviceMcpMode.PRIVATE) AlertDialog(
        onDismissRequest = { selected = null },
        title = { Text(file.name) },
        text = { Text("Autoriza este ficheiro para clientes MCP desta sessão, incluindo o túnel se estiver ligado. Os clientes só recebem os bytes quando os pedem.") },
        confirmButton = { TextButton(onClick = { session.approve(file); selected = null }) { Text("Disponibilizar no MCP") } },
        dismissButton = {
            if (DeviceMcpCatalogue.mediaMime(file) in setOf("image/jpeg", "image/png")) {
                TextButton(onClick = {
                    selected = null
                    message = runCatching { ChatGptPhotoProvider.share(context, file) }.fold(
                        onSuccess = { "" }, onFailure = { "Não foi possível abrir o ChatGPT." },
                    )
                }) { Text("Abrir no ChatGPT") }
            }
        },
    )
}
