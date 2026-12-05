package app.remotetv.android.gadget

import app.remotetv.shared.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Phone side of gadget setup over Bluetooth LE: find a gadget in its setup window, read its identity
 * and key pin, register this phone's key, send Wi-Fi credentials, wait until the gadget joins, then
 * report address + pin + key for the brain. Same flow as the iOS `GadgetProvisioner`; the Bluetooth
 * stack is behind [GadgetScanner] / [GadgetGatt] so the whole state machine runs in unit tests.
 *
 * Not thread-safe: call it from one thread (the UI's), with a [scope] on that thread.
 */
class GadgetProvisioner(
    private val scope: CoroutineScope,
    private val scanner: GadgetScanner,
    private val openGatt: (FoundGadget) -> GadgetGatt,
    private val newKey: () -> GadgetClientKey = { GadgetClientKey.generate() },
    private val timing: Timing = Timing(),
) {
    data class Timing(
        val scanMs: Long = 30_000,
        /** Connect, bond (the owner types the passkey from the label), MTU and discovery. */
        val connectMs: Long = 60_000,
        /** Wait for `status.key` after the key write. */
        val keyConfirmMs: Long = 5_000,
        /** Wait for `status.state == "connected"` after the Wi-Fi write. */
        val joinMs: Long = 40_000,
        /** While joining, re-read `status` this often in case a notification was lost or cut short. */
        val statusPollMs: Long = 3_000,
    )

    sealed interface Phase {
        data object Idle : Phase
        data class Unavailable(val message: String) : Phase
        data class Scanning(val active: Boolean) : Phase
        data class Connecting(val name: String) : Phase
        data object ReadingInfo : Phase
        data class RegisteringKey(val info: GadgetInfo) : Phase
        /** The owner compares [GadgetInfo.shortPin] and enters Wi-Fi; [onWifi] is set if it is already on Wi-Fi. */
        data class Ready(val info: GadgetInfo, val onWifi: GadgetStatus? = null) : Phase
        data class SendingWifi(val info: GadgetInfo) : Phase
        data class Joining(val info: GadgetInfo, val message: String) : Phase
        /** Done: hand [host], [port], [GadgetInfo.pinSha256] and [key] to the brain. */
        data class Joined(val host: String, val port: Int, val info: GadgetInfo, val key: GadgetClientKey?) : Phase
        data class Failed(val message: String) : Phase
    }

    private val _phase = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _found = MutableStateFlow<List<FoundGadget>>(emptyList())
    val found: StateFlow<List<FoundGadget>> = _found.asStateFlow()

    private var scanJob: Job? = null
    private var session: Job? = null
    private var events: Job? = null
    private var gatt: GadgetGatt? = null
    private var key: GadgetClientKey? = null
    private var statusUpdates = Channel<GadgetStatus>(Channel.UNLIMITED)

    fun startScan() {
        stopSession()
        scanJob?.cancel()
        _found.value = emptyList()
        _phase.value = Phase.Scanning(active = true)
        scanJob = scope.launch {
            try {
                withTimeoutOrNull(timing.scanMs) {
                    scanner.scan().collect { g ->
                        _found.value = (_found.value.filter { it.address != g.address } + g).sortedByDescending { it.rssi }
                    }
                }
                if (_phase.value is Phase.Scanning) {
                    _phase.value = if (_found.value.isEmpty()) Phase.Failed(NOT_FOUND) else Phase.Scanning(active = false)
                }
            } catch (e: BleUnavailable) {
                _phase.value = Phase.Unavailable(e.message ?: "Bluetooth is not available.")
            }
        }
    }

    fun connect(target: FoundGadget) {
        scanJob?.cancel()
        stopSession()
        val g = openGatt(target)
        gatt = g
        key = null
        statusUpdates = Channel(Channel.UNLIMITED)
        _phase.value = Phase.Connecting(target.name)
        // Events are hot: listen before connecting so no notification or disconnect is missed.
        events = scope.launch(start = CoroutineStart.UNDISPATCHED) { listen(g) }
        session = scope.launch { runSetup(g) }
    }

    /**
     * Sends the Wi-Fi details. Returns a message for the form if they are invalid (nothing is sent),
     * else null; progress then shows in [phase].
     */
    fun sendWifi(ssid: String, psk: String): String? {
        val ready = _phase.value as? Phase.Ready ?: return "Not connected to the gadget."
        val g = gatt ?: return "Not connected to the gadget."
        val creds = WifiCredentials(ssid.trim(), psk)
        when (creds.problem()) {
            WifiCredentials.Problem.SSID_LENGTH -> return "The network name must be 1 to 32 bytes."
            WifiCredentials.Problem.PSK_LENGTH -> return "The Wi-Fi password must be 8 to 64 characters (or empty for an open network)."
            WifiCredentials.Problem.TOO_LARGE -> return "The network name and password are too long together."
            null -> Unit
        }
        _phase.value = Phase.SendingWifi(ready.info)
        session = scope.launch { runWifi(g, ready.info, creds) }
        return null
    }

    /** The gadget is already on Wi-Fi ([Phase.Ready.onWifi]): use that address without sending credentials. */
    fun useCurrentWifi() {
        val ready = _phase.value as? Phase.Ready ?: return
        val st = ready.onWifi?.takeIf { it.isConnected } ?: return
        finish(ready.info, st)
    }

    fun reset() {
        scanJob?.cancel()
        stopSession()
        _found.value = emptyList()
        _phase.value = Phase.Idle
    }

    private suspend fun listen(g: GadgetGatt) {
        g.events.collect { ev ->
            when (ev) {
                is GattEvent.Notified -> if (ev.uuid == GadgetBle.STATUS) {
                    // A notification cut at the MTU doesn't parse: read the whole value instead.
                    val st = GadgetCodec.decodeStatus(ev.value) ?: readStatus(g)
                    if (st != null) statusUpdates.trySend(st)
                }
                is GattEvent.Disconnected -> if (gatt === g && !isTerminal(_phase.value)) {
                    fail(g, "The gadget disconnected. Hold its button for 2 s and try again.")
                }
            }
        }
    }

    private suspend fun runSetup(g: GadgetGatt) {
        try {
            try {
                withTimeout(timing.connectMs) { g.connect() }
            } catch (e: TimeoutCancellationException) {
                return fail(g, "The gadget did not answer. Hold its button for 2 s, keep the phone close, and retry.")
            }
            val chars = g.characteristics
            if (GadgetBle.INFO !in chars || GadgetBle.WIFI !in chars || GadgetBle.STATUS !in chars) {
                return fail(g, "This gadget's firmware does not match this app.")
            }
            _phase.value = Phase.ReadingInfo
            g.subscribe(GadgetBle.STATUS)
            val info = try {
                GadgetCodec.decodeInfo(g.read(GadgetBle.INFO))
            } catch (e: GadgetCodec.Unreadable) {
                return fail(g, "The gadget sent an unreadable identity.")
            }
            if (GadgetBle.KEY in chars) {
                _phase.value = Phase.RegisteringKey(info)
                val k = newKey()
                // Drain first: the gadget reports the result on `status.key` after the write.
                drainStatus()
                g.write(GadgetBle.KEY, k.encode())
                val st = withTimeoutOrNull(timing.keyConfirmMs) { receiveStatus { it.key != null } } ?: readStatus(g)
                when (val word = st?.key) {
                    "ok" -> key = k
                    null, "" -> return fail(g, "The gadget did not confirm this phone's key. Try again.")
                    else -> return fail(g, GadgetStatus.keyErrorMessage(word))
                }
            }
            _phase.value = Phase.Ready(info, readStatus(g)?.takeIf { it.isConnected })
        } catch (e: GattException) {
            fail(g, gattMessage(e, writingKey = _phase.value is Phase.RegisteringKey))
        } catch (e: BleUnavailable) {
            fail(g, e.message ?: "Bluetooth is not available.", unavailable = true)
        }
    }

    private suspend fun runWifi(g: GadgetGatt, info: GadgetInfo, creds: WifiCredentials) {
        try {
            // Drain before writing: the gadget sets "connecting" before it answers the write.
            drainStatus()
            g.write(GadgetBle.WIFI, creds.encode())
            _phase.value = Phase.Joining(info, "The gadget is joining Wi-Fi…")
            val st = withTimeoutOrNull(timing.joinMs) { awaitJoin(g, info) }
            when {
                st == null -> fail(g, "The gadget did not join Wi-Fi. Check the password and that the network is 2.4 GHz.")
                st.isConnected -> finish(info, st)
                else -> fail(g, st.userMessage)
            }
        } catch (e: GattException) {
            fail(g, gattMessage(e, writingKey = false))
        } catch (e: BleUnavailable) {
            fail(g, e.message ?: "Bluetooth is not available.", unavailable = true)
        }
    }

    /** Returns the first `connected` or `failed` status. */
    private suspend fun awaitJoin(g: GadgetGatt, info: GadgetInfo): GadgetStatus {
        while (true) {
            val st = withTimeoutOrNull(timing.statusPollMs) { statusUpdates.receive() } ?: readStatus(g) ?: continue
            if (st.isConnected || st.isFailed) return st
            if (st.state == "connecting") _phase.value = Phase.Joining(info, st.userMessage)
        }
    }

    private suspend fun readStatus(g: GadgetGatt): GadgetStatus? = try {
        GadgetCodec.decodeStatus(g.read(GadgetBle.STATUS))
    } catch (e: GattException) {
        null
    }

    private suspend fun receiveStatus(match: (GadgetStatus) -> Boolean): GadgetStatus {
        while (true) {
            val st = statusUpdates.receive()
            if (match(st)) return st
        }
    }

    private fun drainStatus() {
        while (statusUpdates.tryReceive().isSuccess) Unit
    }

    private fun finish(info: GadgetInfo, st: GadgetStatus) {
        _phase.value = Phase.Joined(st.ip!!, st.port ?: info.port, info, key)
        stopSession()
    }

    private fun fail(g: GadgetGatt, message: String, unavailable: Boolean = false) {
        if (gatt !== g) return          // an old session: the owner already moved on
        _phase.value = if (unavailable) Phase.Unavailable(message) else Phase.Failed(message)
        stopSession()
    }

    private fun stopSession() {
        val s = session
        val e = events
        session = null
        events = null
        gatt?.close()
        gatt = null
        // Cancel last: this may be called from inside one of these jobs.
        e?.cancel()
        s?.cancel()
    }

    private fun gattMessage(e: GattException, writingKey: Boolean): String = when (e.status) {
        3 -> GadgetStatus.keyErrorMessage("window_closed")
        5, 15, 137 -> "Bluetooth pairing failed. Check the 6-digit passkey on the gadget's label and try again."
        13 -> if (writingKey) "The gadget refused this phone's key." else "The gadget refused the Wi-Fi details."
        else -> "Bluetooth error: ${e.message}"
    }

    companion object {
        const val NOT_FOUND = "No gadget found. Hold its button for 2 s, keep the phone close, and scan again."

        fun isTerminal(p: Phase) = p is Phase.Idle || p is Phase.Failed || p is Phase.Joined || p is Phase.Unavailable

        /** Stores this phone's key where the brain's executor `hello` reads it (same keys as iOS). */
        fun saveKey(store: KeyValueStore, host: String, key: GadgetClientKey) {
            store.put(GadgetBle.storeKidKey(host), key.kid)
            store.put(GadgetBle.storeKeyKey(host), key.key)
        }
    }
}
