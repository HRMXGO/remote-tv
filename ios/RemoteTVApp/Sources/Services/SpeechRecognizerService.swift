import AVFoundation
import Foundation
import Observation
import RemoteTVKit
import Speech

/// On-device speech recognition engine for hold-to-talk voice commands (plan 6.4, 7.1, 7.4, 9.7).
///
/// Behavior:
/// - Requests Microphone and Speech Recognition permissions in context (never at launch).
/// - Uses `SFSpeechRecognizer` with `requiresOnDeviceRecognition = true` when `supportsOnDeviceRecognition`
///   is true. In Local-only mode (plan 9.7 rule 4), refuses any cloud fallback if on-device recognition
///   is unavailable on the device.
/// - Includes `#available(iOS 26.0, *)` seam ready for Apple's `SpeechAnalyzer` + `SpeechTranscriber`
///   API (plan 6.4 & 7.1) once Spike S5 benchmarks it on iOS 26 hardware.
/// - Streams live partial transcripts to the UI and tracks 150 ms stability for optional early commit
///   (default OFF per OD-23 & HUB_API.md).
@MainActor
@Observable
public final class SpeechRecognizerService {
    public enum AuthorizationState: Equatable {
        case notDetermined
        case authorized
        case denied(String)
    }

    public private(set) var authorizationState: AuthorizationState = .notDetermined
    public private(set) var isListening: Bool = false
    public private(set) var liveTranscript: String = ""
    public private(set) var activeEngineLabel: String = "On-device Speech"
    public private(set) var lastError: String?

    private let audioEngine = AVAudioEngine()
    private var speechRecognizer: SFSpeechRecognizer?
    private var recognitionRequest: SFSpeechAudioBufferRecognitionRequest?
    private var recognitionTask: SFSpeechRecognitionTask?
    private var stabilityTracker = PartialStabilityTracker()
    private var currentUtteranceId: String?
    private var committedEarly: Bool = false
    private var onFinalCallback: ((String, String, Bool) -> Void)?

    public init(locale: Locale = .current) {
        self.speechRecognizer = SFSpeechRecognizer(locale: locale)
        refreshEngineLabel()
    }

    public var supportsOnDeviceRecognition: Bool {
        speechRecognizer?.supportsOnDeviceRecognition ?? false
    }

    public func refreshEngineLabel() {
        if #available(iOS 26.0, *) {
            activeEngineLabel = supportsOnDeviceRecognition
                ? "On-device Speech (iOS 26)"
                : "Speech (On-device unavailable)"
        } else {
            activeEngineLabel = supportsOnDeviceRecognition
                ? "On-device SFSpeechRecognizer"
                : "SFSpeechRecognizer (Network only)"
        }
    }

    public func requestPermissionsIfNeeded() async -> Bool {
        let speechStatus = await withCheckedContinuation { continuation in
            SFSpeechRecognizer.requestAuthorization { status in
                continuation.resume(returning: status)
            }
        }
        guard speechStatus == .authorized else {
            authorizationState = .denied("Speech Recognition permission is disabled in iOS Settings.")
            lastError = "Enable Speech Recognition in Settings > RemoteTV to use voice commands."
            return false
        }

        let micGranted = await AVAudioApplication.requestRecordPermission()
        guard micGranted else {
            authorizationState = .denied("Microphone permission is disabled in iOS Settings.")
            lastError = "Enable Microphone access in Settings > RemoteTV to use voice commands."
            return false
        }

        authorizationState = .authorized
        lastError = nil
        return true
    }

    /// Starts hold-to-talk capture and live partial transcription.
    ///
    /// - Parameters:
    ///   - localOnlyMode: When true, fails closed if on-device recognition is unavailable (plan 9.7).
    ///   - onStart: Called with the newly generated `utt` ID so the store can emit `listen.start`.
    public func startListening(
        localOnlyMode: Bool,
        onStart: (String) -> Void
    ) async -> Bool {
        guard !isListening else { return true }
        lastError = nil

        if authorizationState != .authorized {
            let granted = await requestPermissionsIfNeeded()
            guard granted else { return false }
        }

        guard let recognizer = speechRecognizer, recognizer.isAvailable else {
            lastError = "Speech recognizer is currently unavailable on this device."
            return false
        }

        if localOnlyMode && !recognizer.supportsOnDeviceRecognition {
            lastError = "Local-only mode requires on-device speech recognition, which is not available for \(recognizer.locale.identifier)."
            return false
        }

        stopInternal(cancelTask: true)

        do {
            let audioSession = AVAudioSession.sharedInstance()
            try audioSession.setCategory(.record, mode: .measurement, options: [.duckOthers])
            try audioSession.setActive(true, options: .notifyOthersOnDeactivation)

            let request = SFSpeechAudioBufferRecognitionRequest()
            request.shouldReportPartialResults = true
            request.taskHint = .confirmation
            if recognizer.supportsOnDeviceRecognition {
                request.requiresOnDeviceRecognition = true
            }
            if #available(iOS 16.0, *) {
                request.addsPunctuation = false
            }

            let utt = ULID.generate()
            currentUtteranceId = utt
            committedEarly = false
            liveTranscript = ""
            stabilityTracker.reset()
            onFinalCallback = nil

            let inputNode = audioEngine.inputNode
            let recordingFormat = inputNode.outputFormat(forBus: 0)
            inputNode.removeTap(onBus: 0)
            inputNode.installTap(onBus: 0, bufferSize: 1024, format: recordingFormat) { [weak request] buffer, _ in
                request?.append(buffer)
            }

            audioEngine.prepare()
            try audioEngine.start()

            self.recognitionRequest = request
            self.isListening = true
            onStart(utt)

            self.recognitionTask = recognizer.recognitionTask(with: request) { [weak self] result, error in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    if let result {
                        let text = result.bestTranscription.formattedString
                        self.liveTranscript = text
                        let nowMs = Int64(ProcessInfo.processInfo.systemUptime * 1000.0)
                        self.stabilityTracker.recordPartial(text, nowMs: nowMs)

                        if result.isFinal {
                            let uttId = self.currentUtteranceId ?? ULID.generate()
                            let wasEarly = self.committedEarly
                            let callback = self.onFinalCallback
                            self.onFinalCallback = nil
                            self.stopInternal(cancelTask: false)
                            callback?(uttId, text, wasEarly)
                        }
                    }

                    if let error {
                        // Ignore expected cancellation when stopping cleanly.
                        if self.isListening {
                            self.lastError = error.localizedDescription
                        }
                        if let callback = self.onFinalCallback, !self.liveTranscript.isEmpty {
                            let uttId = self.currentUtteranceId ?? ULID.generate()
                            let text = self.liveTranscript
                            let wasEarly = self.committedEarly
                            self.onFinalCallback = nil
                            self.stopInternal(cancelTask: false)
                            callback(uttId, text, wasEarly)
                        } else {
                            self.stopInternal(cancelTask: false)
                        }
                    }
                }
            }
            return true
        } catch {
            lastError = "Unable to start microphone capture: \(error.localizedDescription)"
            stopInternal(cancelTask: true)
            return false
        }
    }

    /// Stops capture on finger release, optionally firing early commit if enabled and stable >= 150 ms
    /// (plan 6.4), and delivers the final transcript to `onFinal`.
    public func finishListening(
        earlyCommitEnabled: Bool,
        onStopListen: (String) -> Void,
        onEarlyCommit: (String, String) -> Void,
        onFinal: @escaping (String, String, Bool) -> Void
    ) {
        guard isListening else { return }
        let utt = currentUtteranceId ?? ULID.generate()
        isListening = false
        onStopListen(utt)

        let nowMs = Int64(ProcessInfo.processInfo.systemUptime * 1000.0)
        if earlyCommitEnabled,
           stabilityTracker.earlySafeCommand(atReleaseMs: nowMs) != nil,
           !liveTranscript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            committedEarly = true
            onEarlyCommit(utt, liveTranscript)
        }

        onFinalCallback = onFinal

        audioEngine.stop()
        audioEngine.inputNode.removeTap(onBus: 0)
        recognitionRequest?.endAudio()
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)

        // Safety deadline: if SFSpeechRecognizer does not deliver `isFinal` within 900 ms after endAudio(),
        // dispatch the last stable transcript so the user is never left hanging.
        let capturedTranscript = liveTranscript
        let wasEarly = committedEarly
        Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(900))
            guard let self, let pending = self.onFinalCallback else { return }
            self.onFinalCallback = nil
            let text = self.liveTranscript.isEmpty ? capturedTranscript : self.liveTranscript
            self.stopInternal(cancelTask: true)
            if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                pending(utt, text, wasEarly)
            }
        }
    }

    public func cancelListening(onStopListen: (String) -> Void) {
        if let utt = currentUtteranceId {
            onStopListen(utt)
        }
        onFinalCallback = nil
        stopInternal(cancelTask: true)
        liveTranscript = ""
    }

    private func stopInternal(cancelTask: Bool) {
        isListening = false
        if audioEngine.isRunning {
            audioEngine.stop()
            audioEngine.inputNode.removeTap(onBus: 0)
        }
        recognitionRequest?.endAudio()
        recognitionRequest = nil
        if cancelTask {
            recognitionTask?.cancel()
        }
        recognitionTask = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
}
