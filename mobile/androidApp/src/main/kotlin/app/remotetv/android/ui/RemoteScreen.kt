package app.remotetv.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.remotetv.shared.LinkState
import app.remotetv.shared.Outcome
import app.remotetv.shared.Status
import app.remotetv.shared.TvSnapshot

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteScreen(
    vm: RemoteViewModel,
    modifier: Modifier = Modifier,
    onOpenSetup: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val s by vm.state.collectAsStateWithLifecycle()
    val caps by vm.caps.collectAsStateWithLifecycle()
    val apps by vm.apps.collectAsStateWithLifecycle()
    val feed by vm.feed.collectAsStateWithLifecycle()
    val prompt by vm.prompt.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val waking by vm.waking.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    var keyboardOpen by remember { mutableStateOf(false) }
    var usePad by rememberSaveable { mutableStateOf(false) }
    var pointerMode by remember { mutableStateOf(false) }
    val surface = ButtonLogic.remoteSurface(settings.tvHost, s.tv)

    LaunchedEffect(surface) {
        if (surface == RemoteSurface.FULL_REMOTE) {
            vm.markFirstReadyFrame()
        } else {
            keyboardOpen = false
        }
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusBanner(s, if (surface == RemoteSurface.FULL_REMOTE) apps.firstOrNull { it.appId == s.app }?.name else null)

        if (surface != RemoteSurface.FULL_REMOTE) {
            OfflineRemoteCard(
                surface = surface,
                waking = waking,
                onTurnOn = { vm.wakeTv() },
                onOpenSetup = onOpenSetup,
                onOpenSettings = onOpenSettings,
            )
            Feed(vm, feed)
            Spacer(Modifier.height(24.dp))
        } else {
            TalkArea(vm, busy)
            NlBox(vm)

            // quick controls
            ButtonRow {
                RepeatKey("Power", {
                    vm.power(ButtonLogic.powerAction(s.tv, s.power))
                }, icon = Icons.Filled.PowerSettingsNew)
                RepeatKey("Home", { vm.key("home") }, icon = Icons.Filled.Home)
                RepeatKey("Back", { vm.key("back") }, icon = Icons.AutoMirrored.Filled.ArrowBack)
                RepeatKey("Play/pause", { vm.key("play_pause") }, icon = Icons.Filled.PlayArrow)
                RepeatKey("Keyboard", { keyboardOpen = true }, icon = Icons.Filled.Keyboard)
            }
            VolumeControl(vm, s)

            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = !usePad, onClick = { usePad = false }, label = { Text("D-pad") })
                Spacer(Modifier.width(8.dp))
                FilterChip(selected = usePad, onClick = { usePad = true }, label = { Text("Swipe pad") })
                if (usePad && caps.pointer) {
                    Spacer(Modifier.width(16.dp))
                    Text("Pointer", style = MaterialTheme.typography.labelMedium)
                    Switch(checked = pointerMode, onCheckedChange = { pointerMode = it }, modifier = Modifier.padding(start = 4.dp))
                }
            }
            if (usePad) SwipePad(vm, pointerMode && caps.pointer) else DPad(vm, Modifier.fillMaxWidth())
            Feed(vm, feed)

            Text("Inputs", style = MaterialTheme.typography.titleSmall)
            val ports = settings.inputPorts().ifEmpty { listOf("HDMI1", "HDMI2", "HDMI3", "HDMI4").map { app.remotetv.shared.InputPort(it) } }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ports.forEach { p ->
                    AssistChip(onClick = { vm.switchInput(p.port) }, label = { Text(p.label ?: p.port) },
                        modifier = Modifier.semantics { contentDescription = "Switch to ${p.label ?: p.port}" })
                }
                AssistChip(onClick = { vm.key("source") }, label = { Text("Source list") })
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Apps", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.refreshApps() }) { Text("Refresh") }
            }
            if (apps.isEmpty()) {
                Text("Apps appear once the TV is connected.", style = MaterialTheme.typography.bodySmall)
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    apps.forEach { a ->
                        Card(Modifier.width(104.dp).clickable { vm.launchApp(a) }.semantics { contentDescription = "Open ${a.name}" }) {
                            Box(Modifier.fillMaxWidth().height(56.dp).padding(8.dp), contentAlignment = Alignment.Center) {
                                Text(a.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (keyboardOpen && surface == RemoteSurface.FULL_REMOTE) KeyboardSheet(vm, onDismiss = { keyboardOpen = false })
    prompt?.let { p ->
        AlertDialog(
            onDismissRequest = { vm.answer("Cancel") },
            title = { Text("Confirm") },
            text = { Text(p.question) },
            confirmButton = {
                p.options.firstOrNull { it != "Cancel" }?.let { opt -> TextButton(onClick = { vm.answer(opt) }) { Text(opt) } }
            },
            dismissButton = { TextButton(onClick = { vm.answer("Cancel") }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun OfflineRemoteCard(
    surface: RemoteSurface,
    waking: Boolean,
    onTurnOn: () -> Unit,
    onOpenSetup: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (surface) {
            RemoteSurface.SETUP -> {
                Button(onClick = onOpenSetup, modifier = Modifier.fillMaxWidth()) {
                    Text("Set up TV")
                }
                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                    Text("Settings")
                }
            }
            RemoteSurface.POWER_READY -> {
                Button(
                    onClick = onTurnOn,
                    enabled = !waking,
                    modifier = Modifier.fillMaxWidth().height(56.dp).semantics { contentDescription = "Turn on TV" },
                ) {
                    Icon(Icons.Filled.PowerSettingsNew, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (waking) "Turning on TV…" else "Turn on TV", style = MaterialTheme.typography.titleMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenSetup, modifier = Modifier.weight(1f)) { Text("Pairing") }
                    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) { Text("Settings") }
                }
            }
            RemoteSurface.NEEDS_ACTION -> {
                Button(onClick = onOpenSetup, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("Pair with TV", style = MaterialTheme.typography.titleMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onTurnOn,
                        enabled = !waking,
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Turn on TV" },
                    ) {
                        Text(if (waking) "Turning on…" else "Turn on TV")
                    }
                    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) { Text("Settings") }
                }
            }
            RemoteSurface.FULL_REMOTE -> Unit
        }
    }
}

@Composable
private fun StatusBanner(s: TvSnapshot, appName: String?) {
    val (text, warn) = when (s.tv) {
        LinkState.CONNECTED -> buildString {
            append("TV ").append(s.power ?: "connected")
            s.volume?.let { append(" · vol ").append(it) }
            if (s.muted == true) append(" · muted")
            (appName ?: s.app)?.let { append(" · ").append(it) }
        } to false
        LinkState.CONNECTING -> "Connecting to the TV…" to false
        LinkState.NEEDS_PAIRING -> "Pair with the TV to use the remote." to true
        LinkState.DENIED -> "The TV refused this phone. Allow it in the TV's Device Connection Manager, then pair again." to true
        LinkState.UNREACHABLE -> "TV isn't connected right now. It may be off, asleep, or on another network." to false
        LinkState.ABSENT -> "No TV set up yet." to true
    }
    val gadget = when (s.gadget) {
        LinkState.CONNECTED -> "gadget connected"
        LinkState.ABSENT -> null
        LinkState.CONNECTING -> "gadget connecting"
        else -> "gadget ${s.gadget.name.lowercase().replace('_', ' ')}"
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (warn) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer)
            .padding(12.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        gadget?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
        s.running?.let { Text("Running: “$it”", style = MaterialTheme.typography.labelSmall) }
    }
}

@Composable
private fun TalkArea(vm: RemoteViewModel, busy: String?) {
    val ctx = LocalContext.current
    val talk by vm.talk.state.collectAsStateWithLifecycle()
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(96.dp).clip(CircleShape)
                .background(if (talk.listening) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                .semantics { contentDescription = "Hold to talk" }
                .pointerInput(granted) {
                    awaitEachGesture {
                        awaitFirstDown()
                        if (!granted) {
                            launcher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            vm.startTalking()
                        }
                        do { val ev = awaitPointerEvent() } while (ev.changes.any { it.pressed })
                        if (granted) vm.stopTalking()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Mic, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(40.dp))
        }
        val line = when {
            talk.listening -> talk.partial.ifEmpty { "Listening…" }
            busy != null -> "Working on “$busy”…"
            talk.error != null -> talk.error!!
            else -> "Hold to talk"
        }
        Text(line, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        if (busy != null) TextButton(onClick = { vm.cancelRunning() }) { Text("Stop") }
    }
}

@Composable
private fun NlBox(vm: RemoteViewModel) {
    val text by vm.nlText.collectAsStateWithLifecycle()
    OutlinedTextField(
        value = text,
        onValueChange = { vm.nlText.value = it },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("Type a command, e.g. “open Netflix”") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
        keyboardActions = KeyboardActions(onSend = { vm.request(text) }),
        trailingIcon = {
            IconButton(onClick = { vm.request(text) }) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send command") }
        },
    )
}

@Composable
private fun Feed(vm: RemoteViewModel, feed: List<Outcome>) {
    if (feed.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        feed.takeLast(3).reversed().forEach { o -> FeedLine(vm, o) }
        if (feed.size > 3) TextButton(onClick = { vm.clearFeed() }) { Text("Clear (${feed.size})") }
    }
}

@Composable
private fun FeedLine(vm: RemoteViewModel, o: Outcome) {
    val color = when (o.status) {
        Status.VERIFIED -> MaterialTheme.colorScheme.primary
        Status.FAILED, Status.UNSUPPORTED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = o.source == "nl") { vm.retry(o) }
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(OutcomeLabels.label(o), color = color, style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(8.dp))
            Text(OutcomeLabels.title(o), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            OutcomeLabels.tierLabel(o)?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
        }
        if (o.detail.isNotBlank()) Text(o.detail, style = MaterialTheme.typography.bodySmall)
        if (o.steps.size > 1) {
            o.steps.forEach { st ->
                Text("${st.n}. ${st.tool} — ${st.status.name.lowercase()}${if (st.detail.isNotBlank()) ": ${st.detail}" else ""}",
                    style = MaterialTheme.typography.labelSmall)
            }
        }
        if (OutcomeLabels.offerDidntWork(o) && o.source == "nl") {
            Text("Didn't work? Tap to edit and resend.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
        }
        if (o.status == Status.FAILED && o.steps.size > 1) {
            Text("Stopped part-way: the TV may be in a menu. Use the D-pad.", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun VolumeControl(vm: RemoteViewModel, s: TvSnapshot) {
    val volume by vm.shownVolume.collectAsStateWithLifecycle()
    val v = volume
    if (s.volumeMode == "absolute" && v != null) {
        var pos by remember(v) { mutableFloatStateOf(v.toFloat()) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RepeatKey("Mute", { vm.mute(s.muted) }, icon = Icons.AutoMirrored.Filled.VolumeOff, size = 48.dp)
            Slider(
                value = pos, onValueChange = { pos = it }, valueRange = 0f..100f,
                onValueChangeFinished = { vm.setVolume(pos.toInt()) },
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "Volume" },
            )
            Text(pos.toInt().toString(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(36.dp))
        }
    } else {
        ButtonRow {
            RepeatKey("Volume down", { vm.key("volume_down") }, icon = Icons.Filled.Remove, onHold = { vm.holdKey("volume_down") })
            RepeatKey("Mute", { vm.mute(s.muted) }, icon = Icons.AutoMirrored.Filled.VolumeOff)
            RepeatKey("Volume up", { vm.key("volume_up") }, icon = Icons.Filled.Add, onHold = { vm.holdKey("volume_up") })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyboardSheet(vm: RemoteViewModel, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf(false) }
    val kbd by vm.keyboard.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { vm.keyboardOpened(); runCatching { focus.requestFocus() } }
    val submit = { vm.keyboardSubmit(text, secret); onDismiss() }   // a submit ends the session itself
    ModalBottomSheet(onDismissRequest = { vm.keyboardClosed(); onDismiss() }) {
        Column(Modifier.padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Type on the TV", style = MaterialTheme.typography.titleMedium)
            Text(
                if (ButtonLogic.typesLive(kbd?.method)) "Types on the TV as you type, through the gadget's USB keyboard."
                else "Open a search box on the TV, type here, then Submit. Apps with their own keyboard, " +
                    "like YouTube and Netflix, can't take phone typing.",
                style = MaterialTheme.typography.bodySmall,
            )
            val bad = kbd?.let { ButtonLogic.untypable(text, it.charset) }.orEmpty()
            OutlinedTextField(
                value = text,
                onValueChange = { v ->
                    if (v.length <= (kbd?.maxLen ?: Int.MAX_VALUE)) { text = v; vm.keyboardChanged(v, secret) }
                },
                isError = bad.isNotEmpty(),
                supportingText = if (bad.isEmpty()) null else {
                    { Text(if (secret) "The USB keyboard can't type some of these characters."
                           else "The USB keyboard can't type: $bad") }
                },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                singleLine = true,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    imeAction = ImeAction.Done,
                    keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = secret, onCheckedChange = { secret = it })
                Text(" Hide text (password)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { submit() }) { Text("Submit") }
            }
        }
    }
}
