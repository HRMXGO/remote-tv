@preconcurrency import AVFoundation
import Foundation
import Observation
import Speech

/// Hold-to-talk speech, on device only (addendum 01 section 3):
/// - iOS 26+: `SpeechAnalyzer` + `SpeechTranscriber` (progressive results, model assets installed on demand);
/// - older iOS: `SFSpeechRecognizer` with `requiresOnDeviceRecognition`; if the device cannot recognise
///   on device for the locale, voice is refused (typed commands still work) rather than sent to a server.
@MainActor
@Observable
final class SpeechService {
    private(set) var isListening = false
    private(set) var liveTranscript = ""
    private(set) var lastError: String?
    private(set) var engineLabel = ""
    private var engine: (any SpeechEngine)?

    init() {
        engineLabel = Self.preferredEngineLabel
    }

    static var preferredEngineLabel: String {
        if #available(iOS 26.0, macOS 26.0, *), SpeechTranscriber.isAvailable { return "SpeechAnalyzer (on device)" }
        return "SFSpeechRecognizer (on device)"
    }

    /// Microphone first, then speech recognition, both in context (plan 7.4).
    func requestPermissions() async -> Bool {
        let mic = await AVAudioApplication.requestRecordPermission()
        guard mic else {
            lastError = "Allow the microphone in Settings › RemoteTV to talk to the TV."
            return false
        }
        let speech = await withCheckedContinuation { (c: CheckedContinuation<SFSpeechRecognizerAuthorizationStatus, Never>) in
            SFSpeechRecognizer.requestAuthorization { c.resume(returning: $0) }
        }
        guard speech == .authorized else {
            lastError = "Allow Speech Recognition in Settings › RemoteTV to talk to the TV."
            return false
        }
        return true
    }

    func start(contextualWords: [String] = []) async -> Bool {
        guard !isListening else { return true }
        lastError = nil
        liveTranscript = ""
        guard await requestPermissions() else { return false }

        let onPartial: @Sendable (String) -> Void = { [weak self] text in
            Task { @MainActor in self?.liveTranscript = text }
        }
        let e: any SpeechEngine
        if #available(iOS 26.0, macOS 26.0, *), SpeechTranscriber.isAvailable {
            e = AnalyzerEngine(onPartial: onPartial)
        } else {
            e = LegacyEngine(onPartial: onPartial)
        }
        do {
            try configureSession(active: true)
            try await e.start(locale: Locale.current, contextualWords: contextualWords)
            engine = e
            engineLabel = e.label
            isListening = true
            return true
        } catch {
            lastError = (error as? SpeechError)?.description ?? error.localizedDescription
            try? configureSession(active: false)
            return false
        }
    }

    /// Ends capture (finger up) and returns the final transcript, or nil when nothing was heard.
    func finish() async -> String? {
        guard let e = engine, isListening else { return nil }
        isListening = false
        engine = nil
        let text = await e.finish()
        try? configureSession(active: false)
        let final = (text.isEmpty ? liveTranscript : text).trimmingCharacters(in: .whitespacesAndNewlines)
        liveTranscript = final
        return final.isEmpty ? nil : final
    }

    func cancel() {
        guard let e = engine else { return }
        engine = nil
        isListening = false
        liveTranscript = ""
        Task { await e.cancel() }
        try? configureSession(active: false)
    }

    private func configureSession(active: Bool) throws {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        if active {
            try session.setCategory(.record, mode: .measurement, options: [.duckOthers])
            try session.setActive(true, options: .notifyOthersOnDeactivation)
        } else {
            try session.setActive(false, options: .notifyOthersOnDeactivation)
        }
        #endif
    }
}

enum SpeechError: Error, CustomStringConvertible {
    case localeUnsupported(String)
    case onDeviceUnavailable(String)
    case recognizerUnavailable
    case audio(String)

    var description: String {
        switch self {
        case .localeUnsupported(let l): "On-device speech does not support \(l) yet. Type your command instead."
        case .onDeviceUnavailable(let l): "This iPhone cannot recognise \(l) on device. Voice stays off so nothing leaves the phone; type instead."
        case .recognizerUnavailable: "Speech recognition is unavailable right now."
        case .audio(let why): "Microphone error: \(why)"
        }
    }
}

protocol SpeechEngine: AnyObject, Sendable {
    var label: String { get }
    func start(locale: Locale, contextualWords: [String]) async throws
    func finish() async -> String
    func cancel() async
}

// MARK: - iOS 26: SpeechAnalyzer

@available(iOS 26.0, macOS 26.0, *)
final class AnalyzerEngine: SpeechEngine, @unchecked Sendable {
    let label = "SpeechAnalyzer (on device)"
    private let onPartial: @Sendable (String) -> Void
    private let audioEngine = AVAudioEngine()
    private var analyzer: SpeechAnalyzer?
    private var transcriber: SpeechTranscriber?
    private var input: AsyncStream<AnalyzerInput>.Continuation?
    private var resultsTask: Task<String, Never>?

    init(onPartial: @escaping @Sendable (String) -> Void) { self.onPartial = onPartial }

    func start(locale: Locale, contextualWords: [String]) async throws {
        guard let supported = await SpeechTranscriber.supportedLocale(equivalentTo: locale) else {
            throw SpeechError.localeUnsupported(locale.identifier)
        }
        let transcriber = SpeechTranscriber(locale: supported, preset: .progressiveTranscription)
        // Model assets are downloaded once, on first use (on device afterwards).
        if let request = try await AssetInventory.assetInstallationRequest(supporting: [transcriber]) {
            try await request.downloadAndInstall()
        }
        let analyzer = SpeechAnalyzer(modules: [transcriber])
        let (stream, continuation) = AsyncStream<AnalyzerInput>.makeStream()
        self.transcriber = transcriber
        self.analyzer = analyzer
        self.input = continuation

        let partial = onPartial
        resultsTask = Task {
            var finalized = ""
            var volatile = ""
            do {
                for try await r in transcriber.results {
                    let t = String(r.text.characters)
                    if r.isFinal { finalized += t; volatile = "" } else { volatile = t }
                    partial(finalized + volatile)
                }
            } catch {}
            return finalized + volatile
        }

        let node = audioEngine.inputNode
        let natural = node.outputFormat(forBus: 0)
        guard let target = await SpeechAnalyzer.bestAvailableAudioFormat(compatibleWith: [transcriber], considering: natural),
              let converter = AVAudioConverter(from: natural, to: target) else {
            throw SpeechError.audio("no compatible audio format")
        }
        let box = ConverterBox(converter: converter, target: target)
        node.removeTap(onBus: 0)
        node.installTap(onBus: 0, bufferSize: 2048, format: natural) { buffer, _ in
            if let converted = box.convert(buffer) { continuation.yield(AnalyzerInput(buffer: converted)) }
        }
        audioEngine.prepare()
        do { try audioEngine.start() } catch { throw SpeechError.audio(error.localizedDescription) }
        try await analyzer.start(inputSequence: stream)
    }

    func finish() async -> String {
        audioEngine.stop()
        audioEngine.inputNode.removeTap(onBus: 0)
        input?.finish()
        try? await analyzer?.finalizeAndFinishThroughEndOfInput()
        // Bounded wait for the last result (the user is waiting with the finger up).
        let task = resultsTask
        return await withTaskGroup(of: String?.self) { group in
            group.addTask { await task?.value }
            group.addTask { try? await Task.sleep(nanoseconds: 1_200_000_000); return nil }
            defer { group.cancelAll() }
            return (await group.next() ?? nil) ?? ""
        }
    }

    func cancel() async {
        audioEngine.stop()
        audioEngine.inputNode.removeTap(onBus: 0)
        input?.finish()
        await analyzer?.cancelAndFinishNow()
        resultsTask?.cancel()
    }
}

/// Converts microphone buffers to the analyzer's format on the audio thread.
final class ConverterBox: @unchecked Sendable {
    let converter: AVAudioConverter
    let target: AVAudioFormat
    init(converter: AVAudioConverter, target: AVAudioFormat) { self.converter = converter; self.target = target }

    func convert(_ buffer: AVAudioPCMBuffer) -> AVAudioPCMBuffer? {
        if buffer.format == target { return buffer }
        let ratio = target.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio + 32)
        guard let out = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: capacity) else { return nil }
        // The input block runs synchronously inside convert(); the box only satisfies the checker.
        final class Feed: @unchecked Sendable { var buffer: AVAudioPCMBuffer?; init(_ b: AVAudioPCMBuffer) { buffer = b } }
        let feed = Feed(buffer)
        var error: NSError?
        converter.convert(to: out, error: &error) { _, status in
            guard let b = feed.buffer else { status.pointee = .noDataNow; return nil }
            feed.buffer = nil
            status.pointee = .haveData
            return b
        }
        return error == nil ? out : nil
    }
}

// MARK: - Older iOS: SFSpeechRecognizer, on device only

final class LegacyEngine: SpeechEngine, @unchecked Sendable {
    let label = "SFSpeechRecognizer (on device)"
    private let onPartial: @Sendable (String) -> Void
    private let audioEngine = AVAudioEngine()
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private let lock = NSLock()
    private var latest = ""
    private var finalContinuation: CheckedContinuation<String, Never>?

    init(onPartial: @escaping @Sendable (String) -> Void) { self.onPartial = onPartial }

    func start(locale: Locale, contextualWords: [String]) async throws {
        guard let recognizer = SFSpeechRecognizer(locale: locale), recognizer.isAvailable else {
            throw SpeechError.recognizerUnavailable
        }
        guard recognizer.supportsOnDeviceRecognition else {
            throw SpeechError.onDeviceUnavailable(locale.identifier)
        }
        let request = SFSpeechAudioBufferRecognitionRequest()
        request.shouldReportPartialResults = true
        request.requiresOnDeviceRecognition = true
        request.taskHint = .confirmation
        request.addsPunctuation = false
        request.contextualStrings = Array(contextualWords.prefix(100))
        self.request = request

        let node = audioEngine.inputNode
        node.removeTap(onBus: 0)
        node.installTap(onBus: 0, bufferSize: 1024, format: node.outputFormat(forBus: 0)) { [weak request] buffer, _ in
            request?.append(buffer)
        }
        audioEngine.prepare()
        do { try audioEngine.start() } catch { throw SpeechError.audio(error.localizedDescription) }

        let partial = onPartial
        task = recognizer.recognitionTask(with: request) { [weak self] result, error in
            guard let self else { return }
            if let result {
                let text = result.bestTranscription.formattedString
                self.lock.withLock { self.latest = text }
                partial(text)
                if result.isFinal { self.resolve() }
            }
            if error != nil { self.resolve() }
        }
    }

    private func resolve() {
        let (c, text) = lock.withLock { () -> (CheckedContinuation<String, Never>?, String) in
            let c = finalContinuation
            finalContinuation = nil
            return (c, latest)
        }
        c?.resume(returning: text)
    }

    func finish() async -> String {
        audioEngine.stop()
        audioEngine.inputNode.removeTap(onBus: 0)
        request?.endAudio()
        let result = await withCheckedContinuation { (c: CheckedContinuation<String, Never>) in
            lock.withLock { finalContinuation = c }
            // Do not leave the user hanging if `isFinal` never comes.
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.9) { [weak self] in self?.resolve() }
        }
        task?.cancel()
        return result
    }

    func cancel() async {
        audioEngine.stop()
        audioEngine.inputNode.removeTap(onBus: 0)
        request?.endAudio()
        task?.cancel()
        resolve()
    }
}
