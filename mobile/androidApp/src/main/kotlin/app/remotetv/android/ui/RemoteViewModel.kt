package app.remotetv.android.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.remotetv.android.RemoteTvApp
import app.remotetv.android.brain.AppSettings
import app.remotetv.android.gadget.AndroidGadgetGatt
import app.remotetv.android.gadget.AndroidGadgetScanner
import app.remotetv.android.gadget.GadgetProvisioner
import app.remotetv.android.discovery.FoundTv
import app.remotetv.android.discovery.TvDiscovery
import app.remotetv.android.speech.HoldToTalk
import app.remotetv.shared.AppInfo
import app.remotetv.shared.BrainCaps
import app.remotetv.shared.KeyboardState
import app.remotetv.shared.BrainPrompt
import app.remotetv.shared.LinkState
import app.remotetv.shared.Outcome
import app.remotetv.shared.TvSnapshot
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

class RemoteViewModel(app: Application) : AndroidViewModel(app) {
    private val holder = (app as RemoteTvApp).holder
    private val brain = holder.brain

    val state: StateFlow<TvSnapshot> = brain.state

    /** Volume for the slider, held through a one-poll gap (see [ButtonLogic.shownVolume]). */
    val shownVolume: StateFlow<Int?> = brain.state
        .scan(null as Int?) { last, snap -> ButtonLogic.shownVolume(last, snap) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val caps: StateFlow<BrainCaps> = brain.capabilities
    val settings: StateFlow<AppSettings> = holder.settings
    val download = holder.downloader.state

    private val _feed = MutableStateFlow<List<Outcome>>(emptyList())
    val feed: StateFlow<List<Outcome>> = _feed.asStateFlow()

    private val _prompt = MutableStateFlow<BrainPrompt?>(null)
    val prompt: StateFlow<BrainPrompt?> = _prompt.asStateFlow()

    private val _apps = MutableStateFlow<List<AppInfo>>(emptyList())
    val apps: StateFlow<List<AppInfo>> = _apps.asStateFlow()

    /** Text of the NL box; tapping a feed line puts its utterance back here (v4 3.2). */
    val nlText = MutableStateFlow("")

    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _waking = MutableStateFlow(false)
    val waking: StateFlow<Boolean> = _waking.asStateFlow()

    private val _setupMessage = MutableStateFlow<String?>(null)
    val setupMessage: StateFlow<String?> = _setupMessage.asStateFlow()

    private val _found = MutableStateFlow<List<FoundTv>>(emptyList())
    val found: StateFlow<List<FoundTv>> = _found.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _nanoStatus = MutableStateFlow("…")
    val nanoStatus: StateFlow<String> = _nanoStatus.asStateFlow()

    val talk = HoldToTalk(app) { holder.settings.value.allowNetworkSpeech }

    private val discovery = TvDiscovery(app)

    /** Gadget setup over Bluetooth (same flow as iOS GadgetSetupView). */
    val gadgetSetup = GadgetProvisioner(viewModelScope, AndroidGadgetScanner(app), { AndroidGadgetGatt(app, it.address) })
    private var promptExpiry: Job? = null
    private var textJob: Job? = null

    init {
        holder.startInBackground()
        viewModelScope.launch {
            brain.outcomes.collect { o ->
                if (OutcomeLabels.showInFeed(o)) _feed.update { (it + o).takeLast(MAX_FEED) }
            }
        }
        viewModelScope.launch {
            brain.prompts.collect { p -> showPrompt(p) }
        }
        viewModelScope.launch {
            // Refresh the app grid whenever the TV link comes up.
            brain.state.distinctUntilChangedBy { it.tv }.collect { s ->
                if (s.tv == LinkState.CONNECTED) refreshApps()
            }
        }
        viewModelScope.launch {
            // Drop cached app list immediately when switching to a different TV host.
            holder.settings.distinctUntilChangedBy { it.tvHost?.trim() }.collect {
                _apps.value = emptyList()
            }
        }
    }

    fun markFirstReadyFrame() = holder.markFirstReadyFrame("remote")

    // ---- Tier 0 buttons -----------------------------------------------------------------
    fun key(k: String) {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        viewModelScope.launch { brain.key(k) }
    }

    /** Press-and-hold (4.8): keyDown, refresh every 100 ms while held, keyUp. */
    fun holdKey(k: String): HoldHandle {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return HoldHandle {}
        val id = UUID.randomUUID().toString()
        val refresher = viewModelScope.launch {
            brain.keyDown(k, id)
            while (true) { delay(100); brain.keyHold(id) }
        }
        return HoldHandle { refresher.cancel(); viewModelScope.launch { brain.keyUp(id) } }
    }

    fun pointer(dx: Int, dy: Int, click: Boolean = false) {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        viewModelScope.launch { brain.pointer(dx, dy, click) }
    }

    // ---- tools from buttons ---------------------------------------------------------------
    fun tool(name: String, args: JsonObject = JsonObject(emptyMap())) {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        viewModelScope.launch { brain.tool(name, args) }
    }

    fun launchApp(app: AppInfo) = tool("launch_app", buildJsonObject { put("app", app.appId); put("content", JsonNull) })
    fun switchInput(port: String) = tool("switch_input", buildJsonObject { put("source", port) })
    fun setVolume(level: Int) = tool("set_volume", buildJsonObject { put("level", level.coerceIn(0, 100)) })
    fun power(on: Boolean) {
        if (on && state.value.tv != LinkState.CONNECTED) {
            wakeTv()
        } else if (on) {
            tool("power", buildJsonObject { put("state", "on") })
        } else if (ButtonLogic.canDispatchRemoteCommand(state.value.tv)) {
            tool("power", buildJsonObject { put("state", "off") })
        }
    }

    /** Explicit disconnected ON wake: coalesces rapid taps and fires saved-target WoL immediately. */
    fun wakeTv() {
        if (_waking.value) return
        viewModelScope.launch {
            _waking.value = true
            try {
                brain.wakeTv()
            } finally {
                _waking.value = false
            }
        }
    }
    fun mute(current: Boolean?) = tool("mute", JsonObject(mapOf("on" to ButtonLogic.muteArg(current))))

    fun refreshApps() {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        viewModelScope.launch {
            runCatching { brain.apps() }.onSuccess { if (it.isNotEmpty()) _apps.value = it }
        }
    }

    // ---- keyboard to the TV (whole field, debounced 50 ms; v4 6.9) -------------------------
    /** The keyboard session in force (method, why, charset, max length), as the hub's kbd.state. */
    val keyboard: StateFlow<KeyboardState?> = brain.keyboard

    fun keyboardOpened() {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        viewModelScope.launch { brain.openKeyboard() }
    }

    /** Sheet dismissed without Submit. */
    fun keyboardClosed() {
        textJob?.cancel()
        viewModelScope.launch { brain.closeKeyboard() }
    }

    /** Live typing only with the gadget's USB keyboard. The TV's own keyboard (network_text) takes
     *  the text once, on Submit: a 2020 TU7000 commits the first string it gets and closes the field.
     *  [secret] (the "Hide text" switch) keeps the text out of logs and outcomes. */
    fun keyboardChanged(text: String, secret: Boolean) {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        if (!ButtonLogic.typesLive(keyboard.value?.method)) return
        textJob?.cancel()
        textJob = viewModelScope.launch { delay(50); brain.text(text, submit = false, secret = secret) }
    }

    fun keyboardSubmit(text: String, secret: Boolean) {
        textJob?.cancel()
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        viewModelScope.launch { brain.text(text, submit = true, secret = secret) }
    }

    // ---- natural language --------------------------------------------------------------
    fun request(utterance: String) {
        if (!ButtonLogic.canDispatchRemoteCommand(state.value.tv)) return
        val u = utterance.trim()
        if (u.isEmpty()) return
        nlText.value = ""
        viewModelScope.launch {
            _busy.value = u
            try { brain.request(u) } finally { _busy.value = null }
        }
    }

    fun cancelRunning() = brain.cancel()

    fun retry(o: Outcome) { nlText.value = o.input }

    fun clearFeed() { _feed.value = emptyList() }

    fun startTalking() = talk.start()

    fun stopTalking() = talk.release { text -> request(text) }

    // ---- confirmation prompts (expire after 30 s, v4 3.4) --------------------------------
    private fun showPrompt(p: BrainPrompt) {
        _prompt.value = p
        promptExpiry?.cancel()
        promptExpiry = viewModelScope.launch {
            delay(PROMPT_TTL_MS)
            if (_prompt.value?.id == p.id) {
                _prompt.value = null
                brain.answer(p.id, "Cancel")
            }
        }
    }

    fun answer(option: String) {
        val p = _prompt.value ?: return
        _prompt.value = null
        promptExpiry?.cancel()
        viewModelScope.launch { brain.answer(p.id, option) }
    }

    // ---- setup -----------------------------------------------------------------------------
    fun scan() = viewModelScope.launch {
        _scanning.value = true
        try {
            _found.value = discovery.scan(restPort = settings.value.tvRestPort)
            if (_found.value.isEmpty()) _setupMessage.value = "No Samsung TV answered. Type its IP address instead."
        } catch (e: Exception) {
            _setupMessage.value = "Scan failed: ${e.message}"
        } finally {
            _scanning.value = false
        }
    }

    fun chooseTv(tv: FoundTv) {
        holder.update {
            it.copy(
                tvHost = tv.host,
                tvMac = AppSettings.resolvedTvMac(it.tvHost, it.tvMac, tv.host, tv.mac),
            )
        }
        _setupMessage.value = "Selected ${tv.name ?: tv.host}. Now pair with the TV."
    }

    fun setTvHost(host: String) = viewModelScope.launch {
        val h = host.trim()
        if (h.isEmpty()) return@launch
        val info = discovery.describe(h, settings.value.tvRestPort)
        holder.update {
            it.copy(
                tvHost = h,
                tvMac = AppSettings.resolvedTvMac(it.tvHost, it.tvMac, h, info.mac),
            )
        }
        _setupMessage.value = if (info.name != null) "Found ${info.name}${info.model?.let { " ($it)" } ?: ""}." else
            "Saved $h. The TV did not answer yet; pairing will retry."
    }

    /** Allow-prompt flow: the TV shows "Allow" once per phone (addendum 4). */
    fun pairTv() = viewModelScope.launch {
        _setupMessage.value = "Look at the TV and choose Allow (you have 30 seconds)…"
        holder.ensureStarted()
        val r = brain.pairTv()
        _setupMessage.value = describePair("TV", r.message, r.state)
        if (brain.state.value.tv == LinkState.CONNECTED) refreshApps()
    }

    fun pairGadget(host: String, port: Int, pin: String?) = viewModelScope.launch {
        val cleanPin = pin?.let { AppSettings.normalizePin(it) }?.takeIf { it.isNotEmpty() }
        holder.update { it.copy(gadgetHost = host.trim(), gadgetPort = port, gadgetPin = cleanPin) }
        _setupMessage.value = "Connecting to the gadget…"
        holder.ensureStarted()
        val r = brain.pairGadget(host.trim(), port, cleanPin)
        _setupMessage.value = describePair("gadget", r.message, r.state)
        // Trust-on-first-use: remember the key the gadget presented so later connects are pinned.
        if (r.ok && cleanPin == null && r.pinSha256 != null) holder.update { it.copy(gadgetPin = r.pinSha256) }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) = holder.update(transform)

    // ---- AI chain ------------------------------------------------------------------------
    fun refreshNanoStatus() = viewModelScope.launch { _nanoStatus.value = holder.gemini.status() }

    fun downloadNano() = viewModelScope.launch {
        runCatching { holder.gemini.download().collect { _nanoStatus.value = it } }
            .onFailure { _nanoStatus.value = "Download failed: ${it.message}" }
        refreshNanoStatus()
    }

    fun startModelDownload(token: String?) {
        if (!token.isNullOrBlank()) holder.downloader.setToken(token)
        holder.downloader.start()
    }

    private val _selfTest = MutableStateFlow<String?>(null)
    val selfTest: StateFlow<String?> = _selfTest.asStateFlow()

    /** Runs one fixed request through each model in the chain (nothing reaches the TV). */
    fun runModelSelfTest() = viewModelScope.launch {
        _selfTest.value = "Testing…"
        val lines = mutableListOf<String>()
        for (m in holder.models) {
            lines += app.remotetv.android.ai.ModelSelfTest.run(m)
            _selfTest.value = lines.joinToString("\n\n") + "\n\nTesting…"
        }
        _selfTest.value = lines.joinToString("\n\n")
    }

    fun cancelModelDownload() = holder.downloader.cancel()
    fun deleteModel() { holder.liteRt.close(); holder.downloader.delete() }

    /** The gadget joined Wi-Fi: keep its key for the executor hello, then connect to it, pinned. */
    fun connectProvisionedGadget(j: GadgetProvisioner.Phase.Joined) {
        j.key?.let { GadgetProvisioner.saveKey(holder.store, j.host, it) }
        pairGadget(j.host, j.port, j.info.pinSha256)
    }

    override fun onCleared() {
        gadgetSetup.reset()
        talk.cancel()
        super.onCleared()
    }

    fun interface HoldHandle { fun release() }

    companion object {
        const val MAX_FEED = 50
        const val PROMPT_TTL_MS = 30_000L

        fun describePair(what: String, result: String, link: LinkState): String = when (link) {
            LinkState.CONNECTED -> "Paired with the $what."
            LinkState.DENIED -> "The $what refused the connection. On the TV: Settings > General > External Device Manager > Device Connection Manager, then allow this phone."
            LinkState.NEEDS_PAIRING -> "No answer from the $what. Try again and press Allow on the TV."
            LinkState.UNREACHABLE -> "Can't reach the $what. Check it is on and on the same Wi-Fi. The Samsung remote still works."
            else -> "Pairing with the $what: $result"
        }
    }
}
