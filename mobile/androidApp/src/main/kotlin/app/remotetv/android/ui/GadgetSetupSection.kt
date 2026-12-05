package app.remotetv.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.remotetv.android.gadget.BLE_PERMISSIONS
import app.remotetv.android.gadget.GadgetProvisioner.Phase
import app.remotetv.android.gadget.hasBlePermissions
import app.remotetv.shared.LinkState

/**
 * Gadget setup over Bluetooth, the same steps and wording as iOS GadgetSetupView: find the gadget in
 * setup mode, pair (Android asks for the 6-digit passkey printed on the gadget), check its key, send
 * the Wi-Fi details, then connect to it on Wi-Fi with that key pinned.
 */
@Composable
fun GadgetSetupSection(vm: RemoteViewModel) {
    val prov = vm.gadgetSetup
    val phase by prov.phase.collectAsStateWithLifecycle()
    val found by prov.found.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        denied = !result.values.all { it }
        if (!denied) prov.startScan()
    }
    val find = { if (hasBlePermissions(context)) prov.startScan() else permissions.launch(BLE_PERMISSIONS) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val p = phase) {
            Phase.Idle -> {
                Text("Plug the RemoteTV gadget into a USB port on the TV, then hold its button for 3 seconds until the light blinks.",
                    style = MaterialTheme.typography.bodySmall)
                if (denied) Text("Remote TV needs “Nearby devices” to find the gadget. Allow it in the app's settings.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Button(onClick = find) { Text("Find the gadget") }
            }
            is Phase.Unavailable -> {
                Text(p.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Button(onClick = find) { Text("Retry") }
            }
            is Phase.Scanning -> {
                Text("Gadgets in setup mode", style = MaterialTheme.typography.labelLarge)
                if (found.isEmpty()) Busy(if (p.active) "Searching…" else GadgetSetupText.NOT_FOUND)
                found.forEach { g ->
                    Card(Modifier.fillMaxWidth().clickable { prov.connect(g) }) {
                        Column(Modifier.padding(12.dp)) {
                            Text(g.name, style = MaterialTheme.typography.bodyLarge)
                            Text("Signal ${g.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (!p.active) OutlinedButton(onClick = find) { Text("Search again") }
            }
            is Phase.Connecting -> {
                Busy("Connecting to ${p.name}…")
                Text("When Android asks for a pairing code, type the 6-digit passkey printed on the gadget.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Phase.ReadingInfo -> Busy("Reading the gadget's identity…")
            is Phase.RegisteringKey -> Busy("Giving the gadget this phone's key…")
            is Phase.Ready -> WifiForm(vm, p)
            is Phase.SendingWifi -> Busy("Sending Wi-Fi details…")
            is Phase.Joining -> Busy(p.message)
            is Phase.Joined -> {
                Text("Gadget on Wi-Fi", style = MaterialTheme.typography.labelLarge)
                Text("Address ${p.host}:${p.port}", style = MaterialTheme.typography.bodyMedium)
                if (state.gadget == LinkState.CONNECTED) {
                    Text("Connected securely.", color = MaterialTheme.colorScheme.primary)
                } else {
                    Button(onClick = { vm.connectProvisionedGadget(p) }, enabled = state.gadget != LinkState.CONNECTING) {
                        Text(if (state.gadget == LinkState.CONNECTING) "Connecting…" else "Connect securely")
                    }
                }
            }
            is Phase.Failed -> {
                Text(p.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Button(onClick = { prov.reset(); find() }) { Text("Start again") }
            }
        }
    }
}

@Composable
private fun WifiForm(vm: RemoteViewModel, p: Phase.Ready) {
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    Text("Check", style = MaterialTheme.typography.labelLarge)
    Text("Gadget ${p.info.id} · firmware ${p.info.fw}", style = MaterialTheme.typography.bodyMedium)
    Text("Key ${p.info.shortPin}", fontFamily = FontFamily.Monospace)
    Text("The key must match the one on the gadget's label. The phone will only talk to a gadget holding this key.",
        style = MaterialTheme.typography.bodySmall)
    p.onWifi?.ip?.let { ip ->
        Text("It is already on Wi-Fi at $ip.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { vm.gadgetSetup.useCurrentWifi() }) { Text("Keep this Wi-Fi") }
    }
    Text("Wi-Fi for the gadget (2.4 GHz)", style = MaterialTheme.typography.labelLarge)
    OutlinedTextField(value = ssid, onValueChange = { ssid = it; problem = null }, label = { Text("Network name") },
        singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = password, onValueChange = { password = it; problem = null }, label = { Text("Password") },
        singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        isError = problem != null, supportingText = problem?.let { { Text(it) } })
    Button(onClick = { problem = vm.gadgetSetup.sendWifi(ssid, password) }, enabled = ssid.isNotBlank()) {
        Text("Send to gadget")
    }
}

@Composable
private fun Busy(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.padding(4.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private object GadgetSetupText {
    const val NOT_FOUND = "No gadget found. Hold its button for 2 s, keep the phone close, and search again."
}
