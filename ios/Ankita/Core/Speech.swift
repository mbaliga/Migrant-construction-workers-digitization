import AVFoundation
import Speech

/// Reads a screen aloud with the phone's own voice. Nothing leaves the phone.
@MainActor
final class Speaker: NSObject, ObservableObject, AVSpeechSynthesizerDelegate {
    /// Which screen is being read, so only its button turns into Stop.
    @Published private(set) var reading: UUID?
    /// Made when Listen is first pressed: starting the phone's voices takes a moment that opening the app should not wait for.
    private lazy var synth: AVSpeechSynthesizer = {
        let s = AVSpeechSynthesizer()
        s.delegate = self
        return s
    }()
    private var last: AVSpeechUtterance?

    /// The best voice on this phone for the language, and the words it can read. Nil when there is none (Odia today): no button is shown then.
    /// Asking the phone for its voices can take a second, so AppModel does it once for each language and away from the screen.
    nonisolated static func voice(for language: Language) -> (AVSpeechSynthesisVoice, Language)? {
        let all = AVSpeechSynthesisVoice.speechVoices()
        for way in language.spokenAs {
            let fits = all.filter { $0.language.hasPrefix(way.voice) && ($0.language == way.voice || way.voice.contains("-") || $0.language.dropFirst(way.voice.count).first == "-") }
            // Leave out the joke voices, and prefer the clearest one the owner has downloaded
            let real = fits.filter { !isJoke($0) }
            if let best = real.max(by: { $0.quality.rawValue < $1.quality.rawValue }) { return (best, way.words) }
        }
        return nil
    }

    nonisolated private static func isJoke(_ v: AVSpeechSynthesisVoice) -> Bool {
        if #available(iOS 17, *) { return v.voiceTraits.contains(.isNoveltyVoice) }
        return v.identifier.contains("speech.synthesis.voice")
    }

    func toggle(_ screen: UUID, _ lines: [String], voice: AVSpeechSynthesisVoice) {
        if reading == screen { return stop() }
        stop()
        // Heard even when the ring switch is off: the worker pressed the button to hear it.
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: .duckOthers)
        try? AVAudioSession.sharedInstance().setActive(true)
        let parts = lines.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        guard !parts.isEmpty else { return }
        reading = screen
        for text in parts {
            let u = AVSpeechUtterance(string: text)
            u.voice = voice
            u.rate = AVSpeechUtteranceDefaultSpeechRate * 0.9
            u.postUtteranceDelay = 0.25
            last = u
            synth.speak(u)
        }
    }

    /// Every step through the app calls this. With nothing being read it must do nothing, because letting go of the sound holds up the screen.
    func stop() {
        guard reading != nil else { return }
        last = nil
        reading = nil
        if synth.isSpeaking { synth.stopSpeaking(at: .immediate) }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish u: AVSpeechUtterance) {
        let done = ObjectIdentifier(u)
        Task { @MainActor in if let last = self.last, ObjectIdentifier(last) == done { self.stop() } }
    }
}

/// Turns one spoken question into words, on the phone only. Where the phone cannot do that for the language, the app offers the pictures alone
/// instead of sending a worker's voice to anyone.
@MainActor
final class Ear: ObservableObject {
    enum Outcome { case heard(String), nothing, notAllowed }

    @Published private(set) var isListening = false
    private let engine = AVAudioEngine()
    private var task: SFSpeechRecognitionTask?
    private var request: SFSpeechAudioBufferRecognitionRequest?

    static func recogniser(for language: Language) -> SFSpeechRecognizer? {
        for way in language.spokenAs {
            let id = way.voice.contains("-") ? way.voice : way.voice + "-IN"
            if let r = SFSpeechRecognizer(locale: Locale(identifier: id)), r.supportsOnDeviceRecognition { return r }
        }
        return nil
    }

    func listen(_ language: Language) async -> Outcome {
        guard !isListening, let recogniser = Self.recogniser(for: language), recogniser.isAvailable else { return .nothing }
        let speech: Bool = await withCheckedContinuation { c in SFSpeechRecognizer.requestAuthorization { c.resume(returning: $0 == .authorized) } }
        guard speech else { return .notAllowed }
        let mic: Bool = await withCheckedContinuation { c in AVAudioSession.sharedInstance().requestRecordPermission { c.resume(returning: $0) } }
        guard mic else { return .notAllowed }

        isListening = true
        defer { finish() }
        do {
            let audio = AVAudioSession.sharedInstance()
            try audio.setCategory(.record, mode: .measurement, options: .duckOthers)
            try audio.setActive(true)
            let request = SFSpeechAudioBufferRecognitionRequest()
            request.requiresOnDeviceRecognition = true
            request.shouldReportPartialResults = true
            self.request = request
            let input = engine.inputNode
            let format = input.outputFormat(forBus: 0)
            guard format.sampleRate > 0 else { return .nothing }
            input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in request.append(buffer) }
            engine.prepare()
            try engine.start()
        } catch { return .nothing }

        // Done when the phone says so, after a second and a half of silence, or after eight seconds.
        let box = Heard()
        task = recogniser.recognitionTask(with: request!) { result, error in
            Task { @MainActor in
                if let result { box.text = result.bestTranscription.formattedString; box.at = Date() }
                if error != nil || result?.isFinal == true { box.isDone = true }
            }
        }
        let began = Date()
        while !box.isDone, Date().timeIntervalSince(began) < 8 {
            if !box.text.isEmpty, Date().timeIntervalSince(box.at) > 1.5 { break }
            try? await Task.sleep(for: .milliseconds(100))
            if Task.isCancelled { return .nothing }
        }
        return box.text.isEmpty ? .nothing : .heard(box.text)
    }

    private func finish() {
        engine.stop()
        engine.inputNode.removeTap(onBus: 0)
        request?.endAudio()
        task?.cancel()
        request = nil
        task = nil
        isListening = false
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    @MainActor private final class Heard {
        var text = ""
        var at = Date()
        var isDone = false
    }
}
