import AVFoundation
import Foundation

@MainActor
final class DriverAudio {
    var onSpeech: ((Data, Date) -> Void)?
    var onStatus: ((String) -> Void)?

    private var recorder: AVAudioRecorder?
    private var recordingURL: URL?
    private var player: AVAudioPlayer?
    private var recordTimer: Timer?
    private var playTimer: Timer?
    private var beganAt = Date()
    private var lastVoice: Date?
    private var firstVoice: Date?
    private var noiseFloor = 0.002

    func requestPermission() async -> Bool {
        await withCheckedContinuation { continuation in
            AVAudioSession.sharedInstance().requestRecordPermission { granted in
                continuation.resume(returning: granted)
            }
        }
    }

    func record() throws {
        stopPlayback()
        discardRecording()
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.defaultToSpeaker, .allowBluetooth])
        try session.setActive(true)
        let address = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".wav")
        recordingURL = address
        let capture = try AVAudioRecorder(url: address, settings: [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVSampleRateKey: 16_000,
            AVNumberOfChannelsKey: 1,
            AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false
        ])
        capture.isMeteringEnabled = true
        guard capture.record() else {
            discardRecording()
            throw APIError("Микрофон не запустился.")
        }
        recorder = capture
        beganAt = Date()
        firstVoice = nil
        lastVoice = nil
        noiseFloor = 0.002
        onStatus?("Слушаю…")
        recordTimer = Timer.scheduledTimer(withTimeInterval: 0.035, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.readLevel() }
        }
    }

    func finishRecording() {
        let end = lastVoice
        let first = firstVoice
        recorder?.stop()
        recorder = nil
        let bytes = recordingURL.flatMap { try? Data(contentsOf: $0) }
        discardRecording()
        guard let end, let first, end.timeIntervalSince(first) > 0.075, let bytes, bytes.count > 44 else {
            onStatus?("Речь не распознана. Повторите фразу.")
            return
        }
        onSpeech?(bytes, end)
    }

    func discardRecording() {
        recordTimer?.invalidate()
        recordTimer = nil
        recorder?.stop()
        recorder = nil
        if let recordingURL { try? FileManager.default.removeItem(at: recordingURL) }
        recordingURL = nil
        firstVoice = nil
        lastVoice = nil
    }

    func play(_ data: Data, started: @escaping (Date) -> Void, finished: @escaping (Bool) -> Void) throws {
        discardRecording()
        stopPlayback()
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playback, mode: .spokenAudio)
        try session.setActive(true)
        let audio = try AVAudioPlayer(data: data)
        audio.prepareToPlay()
        guard audio.play() else { throw APIError("Не удалось воспроизвести ответ.") }
        player = audio
        var startedAt: Date?
        let requestedAt = Date()
        playTimer = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { [weak self, weak audio] _ in
            Task { @MainActor in
                guard let self, let audio, self.player === audio else { return }
                if startedAt == nil, audio.currentTime > 0 {
                    startedAt = Date()
                    started(startedAt!)
                }
                if !audio.isPlaying && (startedAt != nil || Date().timeIntervalSince(requestedAt) > 0.7) {
                    self.stopPlayback()
                    finished(startedAt != nil)
                }
            }
        }
    }

    func stopPlayback() {
        playTimer?.invalidate()
        playTimer = nil
        player?.stop()
        player = nil
    }

    func deactivate() {
        discardRecording()
        stopPlayback()
        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
    }

    private func readLevel() {
        guard let recorder else { return }
        guard recorder.isRecording else {
            discardRecording()
            onStatus?("Микрофон остановился. Нажмите, чтобы повторить.")
            return
        }
        recorder.updateMeters()
        let now = Date()
        let level = pow(10, Double(recorder.averagePower(forChannel: 0)) / 20)
        if level > max(0.012, noiseFloor * 2.6) {
            if firstVoice == nil {
                firstVoice = now
                onStatus?("Слышу вас…")
            }
            lastVoice = now
        } else if firstVoice == nil {
            noiseFloor = min(0.05, 0.9 * noiseFloor + 0.1 * level)
        }
        let silence = lastVoice.map { now.timeIntervalSince($0) > 0.4 } ?? false
        if silence || now.timeIntervalSince(beganAt) > 12 { finishRecording() }
    }
}
