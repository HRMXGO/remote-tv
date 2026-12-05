package app.remotetv.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.remotetv.shared.LinkState

/**
 * First run (v4 3.1 as amended by addendum 1): find the TV, pair with it (the TV shows Allow once
 * per phone), then optionally set up the gadget over Bluetooth ([GadgetSetupSection]) or enter the
 * address and key pin of one that is already on Wi-Fi.
 */
@Composable
fun SetupScreen(vm: RemoteViewModel, modifier: Modifier = Modifier, onDone: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val found by vm.found.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val message by vm.setupMessage.collectAsStateWithLifecycle()
    var host by remember(settings.tvHost) { mutableStateOf(settings.tvHost.orEmpty()) }
    var gHost by remember(settings.gadgetHost) { mutableStateOf(settings.gadgetHost.orEmpty()) }
    var gPort by remember(settings.gadgetPort) { mutableStateOf(settings.gadgetPort.toString()) }
    var gPin by remember(settings.gadgetPin) { mutableStateOf(settings.gadgetPin.orEmpty()) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        message?.let {
            Card(Modifier.fillMaxWidth()) { Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
        }

        Text("1. Find the TV", style = MaterialTheme.typography.titleMedium)
        Text("Phone and TV must be on the same Wi-Fi. On the TV, turn on Settings > General > Network > Expert Settings > Power On with Mobile.",
            style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { vm.scan() }, enabled = !scanning) { Text(if (scanning) "Scanning…" else "Scan the network") }
            if (scanning) CircularProgressIndicator(Modifier.padding(start = 12.dp))
        }
        found.forEach { tv ->
            Card(Modifier.fillMaxWidth().clickable { vm.chooseTv(tv) }) {
                Column(Modifier.padding(12.dp)) {
                    Text(tv.name ?: "Samsung TV", style = MaterialTheme.typography.bodyLarge)
                    Text(listOfNotNull(tv.host, tv.model, tv.mac?.let { "MAC $it" }).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        OutlinedTextField(
            value = host, onValueChange = { host = it }, label = { Text("TV IP address") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedButton(onClick = { vm.setTvHost(host) }) { Text("Use this address") }

        HorizontalDivider()
        Text("2. Pair with the TV", style = MaterialTheme.typography.titleMedium)
        Text("The TV will ask whether to allow “${settings.tvName}”. Choose Allow with the Samsung remote.",
            style = MaterialTheme.typography.bodySmall)
        Text("TV link: ${state.tv.name.lowercase().replace('_', ' ')}", style = MaterialTheme.typography.labelMedium)
        Button(onClick = { vm.pairTv() }, enabled = !settings.tvHost.isNullOrBlank()) { Text("Pair with the TV") }

        HorizontalDivider()
        Text("3. Gadget (optional)", style = MaterialTheme.typography.titleMedium)
        Text("The gadget plugs into the TV's USB port and adds a keyboard, IR and HDMI-CEC.",
            style = MaterialTheme.typography.bodySmall)
        GadgetSetupSection(vm)
        Text("Already on Wi-Fi? Enter its address and key fingerprint. Leave the fingerprint empty to trust the first key seen.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(value = gHost, onValueChange = { gHost = it }, label = { Text("Gadget address") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        OutlinedTextField(value = gPort, onValueChange = { gPort = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        OutlinedTextField(value = gPin, onValueChange = { gPin = it }, label = { Text("Key fingerprint (SHA-256)") }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        Text("Gadget link: ${state.gadget.name.lowercase().replace('_', ' ')}", style = MaterialTheme.typography.labelMedium)
        Button(onClick = { vm.pairGadget(gHost, gPort.toIntOrNull() ?: 7878, gPin) }, enabled = gHost.isNotBlank()) { Text("Connect the gadget") }

        HorizontalDivider()
        Button(onClick = onDone, enabled = state.tv == LinkState.CONNECTED || !settings.tvHost.isNullOrBlank()) { Text("Go to the remote") }
    }
}
