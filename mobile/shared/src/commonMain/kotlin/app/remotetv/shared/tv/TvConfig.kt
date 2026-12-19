package app.remotetv.shared.tv

/** Samsung driver configuration; port of hub/remotetv/tv/config.py (`SamsungConfig`). Times in ms. */
data class TvConfig(
    val host: String = "",
    val name: String = "RemoteTV",          // client name shown on the TV; the token is bound to it
    val restPort: Int = 8001,
    val wsPort: Int = 8002,
    val tls: Boolean = true,                 // false: ws:// on wsPort with no token (pre-2016 sets, simulator --no-tls)
    val upnpPort: Int = 9197,
    val upnpDescPath: String = "/dmr",
    // Wake-on-LAN
    val macWired: String = "",
    val macWireless: String = "",
    val wolHost: String = "255.255.255.255",
    val wolPort: Int = 9,
    val wolPackets: Int = 3,
    val wolIntervalMs: Long = 100,
    // certificate pinning: "warn" flags a changed cert and still connects; "enforce" refuses
    val pinPolicy: String = "warn",
    // timing
    val keyIntervalMs: Long = 150,
    val connectTimeoutMs: Long = 4000,
    val promptDetectMs: Long = 1500,         // no connect event by then => TV is showing Allow
    val allowTimeoutMs: Long = 30_000,
    val restTimeoutMs: Long = 2000,
    val keepaliveMs: Long = 30_000,          // 0 disables WS ping
    val reconnectBackoffMs: List<Long> = listOf(500, 1000, 2000, 5000),
    val sleepPollMs: Long = 10_000,
    val autoReconnect: Boolean = true,
    val launchVerifyMs: Long = 3000,
    // POST applications/<id> answers only once the app has started (2020 TU7000: ~4.3 s). With
    // restTimeoutMs it timed out and the app was launched again over the WebSocket.
    val launchTimeoutMs: Long = 6000,
    val launchActionType: String = "DEEP_LINK",
    val installedAppsTimeoutMs: Long = 2000,
    // GET applications/<id> is slow and serialized on some sets (2020 TU7000: ~1.5 s each,
    // queued requests wait for each other), so it gets its own, longer timeout.
    val appStatusTimeoutMs: Long = 5000,
    // text entry (6.9)
    val textReceivedBroadcast: Boolean = true,  // custom.remote.textReceived once per TV keyboard
    // On submit, wait this long for the TV to commit the text and close its field by itself
    // (2020 TU7000: ~0.5 s); only if it doesn't, send SendInputEnd / Enter.
    val textCommitWaitMs: Long = 1500,
    val textSubmit: String = "input_end",    // input_end | enter
    // audio output decides what "volume" means (6.7): tv_speakers | audio_system | other | unknown
    val audioOutput: String = "tv_speakers",
    // signals proven strong for this TV (4.4), e.g. ["rest_power_field", "ws_session"]
    val evidenceStrong: List<String> = emptyList(),
    // Saved-session handshake deadline (separate from the 30 s first-pair allowTimeoutMs).
    val savedConnectTimeoutMs: Long = 3_000,
    // Consecutive silent saved connects before automatic retries pause until credible fresh boot evidence.
    val savedSilentLimit: Int = SILENT_CONNECT_LIMIT,
    // Legacy reconnect sets DENIED when silent retries exhaust; Android saved-only mode stays UNREACHABLE.
    val silentExhaustionDenied: Boolean = true,
    // Healthy connected sessions idle for less than this are reused immediately without a liveness probe.
    val livenessFreshMs: Long = 15_000,
) {
    val macs: List<String> get() = listOf(macWired, macWireless).filter { it.isNotEmpty() }

    companion object {
        /** Ports of the Python simulator (`python -m sim --port-base B`). */
        fun forSim(portBase: Int = 18000, host: String = "127.0.0.1", tls: Boolean = true): TvConfig = TvConfig(
            host = host, restPort = portBase + 1, wsPort = portBase + 2, upnpPort = portBase + 197,
            wolHost = host, wolPort = portBase + 9, tls = tls,
            macWireless = "02:00:5E:10:00:01", macWired = "02:00:5E:10:00:02",
        )
    }
}
