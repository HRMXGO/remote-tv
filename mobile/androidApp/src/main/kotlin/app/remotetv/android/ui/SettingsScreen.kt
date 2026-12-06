package app.remotetv.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.remotetv.android.ai.ModelDownloader
import app.remotetv.android.brain.AppSettings

@Composable
fun SettingsScreen(vm: RemoteViewModel, modifier: Modifier = Modifier) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val caps by vm.caps.collectAsStateWithLifecycle()
    val nano by vm.nanoStatus.collectAsStateWithLifecycle()
    val dl by vm.download.collectAsStateWithLifecycle()
    val selfTest by vm.selfTest.collectAsStateWithLifecycle()
    val tv by vm.state.collectAsStateWithLifecycle()
    var powerUrl by remember(s.powerModelUrl) { mutableStateOf(s.powerModelUrl) }
    var wakeUrl by remember(s.aiWakeUrl) { mutableStateOf(s.aiWakeUrl) }
    var inputs by remember(s.inputs) { mutableStateOf(s.inputs) }
    var modelUrl by remember(s.modelUrl) { mutableStateOf(s.modelUrl) }
    var token by remember { mutableStateOf("") }
    var askConsent by remember { mutableStateOf(false) }
    var restPort by remember(s.tvRestPort) { mutableStateOf(s.tvRestPort.toString()) }
    var wsPort by remember(s.tvWsPort) { mutableStateOf(s.tvWsPort.toString()) }
    var upnpPort by remember(s.tvUpnpPort) { mutableStateOf(s.tvUpnpPort.toString()) }
    LaunchedEffect(Unit) { vm.refreshNanoStatus() }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("On-device AI", style = MaterialTheme.typography.titleMedium)
        Text("Simple commands use the instant fast path. Other requests go to the first available model below, " +
            "and every answer is checked against the same rules and risk policy before anything is sent to the TV. " +
            (if (s.powerModelOrNull() != null) "With power mode on, those requests go to your AI computer first. "
            else "Nothing leaves the phone. ") +
            "Active chain: ${caps.models.joinToString(" → ").ifEmpty { "fast path only" }}",
            style = MaterialTheme.typography.bodySmall)

        Toggle("Gemini Nano (Android AICore)", s.useGeminiNano) { v -> vm.updateSettings { it.copy(useGeminiNano = v) }; vm.refreshNanoStatus() }
        Text("Status: $nano", style = MaterialTheme.typography.labelMedium)
        if (nano == "downloadable") OutlinedButton(onClick = { vm.downloadNano() }) { Text("Prepare Gemini Nano") }

        Toggle("Downloaded model (LiteRT-LM)", s.useLiteRt) { v -> vm.updateSettings { it.copy(useLiteRt = v) } }
        when (val d = dl) {
            is ModelDownloader.State.Ready -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Model downloaded", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.deleteModel() }) { Text("Delete") }
            }
            is ModelDownloader.State.Downloading -> Column {
                val total = d.total
                if (total != null && total > 0) LinearProgressIndicator(progress = { d.bytes.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${d.bytes / (1024 * 1024)} MB${total?.let { " of ${it / (1024 * 1024)} MB" } ?: ""}",
                        style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { vm.cancelModelDownload() }) { Text("Pause") }
                }
            }
            is ModelDownloader.State.Failed -> Text(d.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
            ModelDownloader.State.Missing -> Unit
        }
        if (dl !is ModelDownloader.State.Ready && dl !is ModelDownloader.State.Downloading) {
            OutlinedTextField(value = modelUrl, onValueChange = { modelUrl = it }, label = { Text("Model URL (empty = default)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text("Access token for gated models (optional)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { vm.updateSettings { it.copy(modelUrl = modelUrl.trim()) }; askConsent = true }) { Text("Download model…") }
        }

        OutlinedButton(onClick = { vm.runModelSelfTest() }) { Text("Test the models") }
        selfTest?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

        HorizontalDivider()
        Text("Power mode", style = MaterialTheme.typography.titleMedium)
        Text("Inkling on your own AI computer (the DGX Spark) answers the requests the fast path can't, before the " +
            "phone's models. The phone reaches it over Tailscale (keep Tailscale on) or your Wi-Fi. Requests go only " +
            "to that computer.", style = MaterialTheme.typography.bodySmall)
        val powerUrlOk = AppSettings.normalizeUrl(powerUrl, AppSettings.MODEL_PATH) != null
        val wakeUrlOk = wakeUrl.isBlank() || AppSettings.normalizeUrl(wakeUrl) != null
        OutlinedTextField(value = powerUrl, onValueChange = { powerUrl = it }, label = { Text("Model server") }, placeholder = { Text("http://100.x.y.z:8000/v1") },
            singleLine = true, isError = powerUrl.isNotBlank() && !powerUrlOk,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = wakeUrl, onValueChange = { wakeUrl = it }, label = { Text("AI manager (optional)") }, placeholder = { Text("http://100.x.y.z:8090") },
            singleLine = true, isError = !wakeUrlOk,
            supportingText = { Text("It starts the model when you open the remote and lets it sleep when idle. Empty: the model is always on.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { vm.updateSettings { it.copy(powerModelUrl = powerUrl.trim(), aiWakeUrl = wakeUrl.trim()) } },
            enabled = (powerUrlOk || powerUrl.isBlank()) && wakeUrlOk) { Text("Save addresses") }
        val savedOk = AppSettings.normalizeUrl(s.powerModelUrl, AppSettings.MODEL_PATH) != null
        Toggle("Power mode", s.powerMode && savedOk, enabled = savedOk) { v -> vm.updateSettings { it.copy(powerMode = v) } }
        if (s.powerModelOrNull() != null)
            Text("AI computer: ${aiComputerStatus(tv.ai)}", style = MaterialTheme.typography.labelMedium)

        HorizontalDivider()
        Text("Voice", style = MaterialTheme.typography.titleMedium)
        Text("Speech engine: ${vm.talk.engineLabel()}", style = MaterialTheme.typography.labelMedium)
        Toggle("Allow network speech recognition when on-device is unavailable", s.allowNetworkSpeech) { v ->
            vm.updateSettings { it.copy(allowNetworkSpeech = v) }
        }

        HorizontalDivider()
        Text("TV", style = MaterialTheme.typography.titleMedium)
        Toggle("TV speakers (exact volume slider)", s.audioOutput == "tv_speakers") { v ->
            vm.updateSettings { it.copy(audioOutput = if (v) "tv_speakers" else "external") }
        }
        val badInputs = AppSettings.invalidInputs(inputs)
        OutlinedTextField(value = inputs, onValueChange = { inputs = it }, label = { Text("Inputs, e.g. HDMI1=PlayStation, HDMI2=Apple TV") },
            isError = badInputs.isNotEmpty(),
            supportingText = if (badInputs.isEmpty()) null else {
                { Text("Unknown input ${badInputs.joinToString { "“$it”" }}. Use HDMI1 to HDMI4 or TV.") }
            },
            modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { vm.updateSettings { it.copy(inputs = inputs) } }, enabled = badInputs.isEmpty()) { Text("Save inputs") }

        HorizontalDivider()
        Text("Advanced (test rigs)", style = MaterialTheme.typography.titleMedium)
        Toggle("Secure WebSocket (wss :8002)", s.tvTls) { v -> vm.updateSettings { it.copy(tvTls = v) } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PortField("REST", restPort, Modifier.weight(1f)) { restPort = it }
            PortField("WS", wsPort, Modifier.weight(1f)) { wsPort = it }
            PortField("UPnP", upnpPort, Modifier.weight(1f)) { upnpPort = it }
        }
        OutlinedButton(onClick = {
            vm.updateSettings {
                it.copy(
                    tvRestPort = restPort.toIntOrNull() ?: 8001,
                    tvWsPort = wsPort.toIntOrNull() ?: 8002,
                    tvUpnpPort = upnpPort.toIntOrNull() ?: 9197,
                )
            }
        }) { Text("Save ports") }
    }

    if (askConsent) {
        AlertDialog(
            onDismissRequest = { askConsent = false },
            title = { Text("Download a language model?") },
            text = {
                Text("This downloads a 1–2 GB model file from ${s.modelUrl.ifBlank { "Hugging Face (default model)" }} " +
                    "and stores it on this phone. Use Wi-Fi. The model runs entirely on the phone; your requests are not sent anywhere.")
            },
            confirmButton = {
                TextButton(onClick = {
                    askConsent = false
                    vm.updateSettings { it.copy(modelConsent = true) }
                    vm.startModelDownload(token)
                }) { Text("Download") }
            },
            dismissButton = { TextButton(onClick = { askConsent = false }) { Text("Not now") } },
        )
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** TvSnapshot.ai (the AI manager's state, shared AiWake) as a settings line. */
internal fun aiComputerStatus(state: String): String = when (state) {
    "ready" -> "ready"
    "starting" -> "starting the model (a couple of minutes)"
    "off" -> "asleep; it wakes when you open the remote"
    "failed" -> "the model couldn't start"
    "unreachable" -> "can't reach it. Is it on, and is Tailscale on for this phone?"
    "none" -> "no AI manager set; the model is assumed to be on"
    else -> state
}

@Composable
private fun PortField(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { onChange(it.filter(Char::isDigit)) }, label = { Text(label) },
        singleLine = true, modifier = modifier, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}
