import Foundation
import SwiftUI

enum DriverLanguage: String, Codable, Hashable {
    case russian = "ru"
    case sakha = "sah"
}

@MainActor
final class DriverModel: ObservableObject {
    enum VoiceState: Equatable { case idle, permission, recording, transcribing, reply }

    @Published private(set) var state: DriverState?
    @Published private(set) var banner = ""
    @Published private(set) var caption = ""
    @Published private(set) var transcript = ""
    @Published private(set) var reply = ""
    @Published private(set) var voiceState = VoiceState.idle
    @Published private(set) var busy = false
    @Published private(set) var logFile: URL?
    @Published private(set) var connection: CopilotConnection?
    @Published var language = DriverLanguage(rawValue: UserDefaults.standard.string(forKey: "drive_language") ?? "") ?? .russian {
        didSet {
            UserDefaults.standard.set(language.rawValue, forKey: "drive_language")
            if language == .sakha { cancelInput(); cancelSpeech() }
        }
    }
    @Published var sound = UserDefaults.standard.object(forKey: "sounds") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(sound, forKey: "sounds")
            if !sound { cancelSpeech() }
        }
    }

    private let api = DriveAPI()
    private let audio = DriverAudio()
    private var voiceTask: Task<Void, Never>?
    private var playbackTask: Task<Void, Never>?
    private var version = 0
    private var refreshing = false
    private var activeScene = true
    private var heard = Set<String>()
    private var dialogue: [[String]] = []

    init() {
        audio.onSpeech = { [weak self] pcm, at in self?.transcribe(pcm, at: at) }
        audio.onStatus = { [weak self] message in
            guard let self else { return }
            self.caption = message
            if message.hasPrefix("Речь") || message.hasPrefix("Микрофон") {
                self.audio.deactivate()
                self.voiceState = .idle
            }
        }
    }

    func poll() async {
        while !Task.isCancelled {
            if activeScene && (state == nil || state?.playing == true) { await refresh() }
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
    }

    func refresh() async {
        guard !refreshing, !busy else { return }
        refreshing = true
        let expected = version
        defer { refreshing = false }
        do {
            let projection = try await api.state()
            if expected == version {
                apply(projection)
                banner = ""
            }
        } catch {
            if expected == version && !Task.isCancelled {
                banner = state == nil ? "Не удалось открыть смену. Проверьте интернет." : error.localizedDescription
            }
        }
    }

    func playback(_ action: String) async {
        if action != "play" { cancelSpeech() }
        await update { try await api.playback(action) }
    }

    func saveProfile(_ minFare: Int, _ maxPickup: Double?) async {
        await update { try await api.preferences(minFare: minFare, maxPickupKm: maxPickup) }
    }

    func checkCopilot() async {
        connection = nil
        do {
            connection = try await api.copilotConnection()
        } catch {
            if !Task.isCancelled { connection = CopilotConnection(status: "offline", model: nil) }
        }
    }

    @discardableResult
    func ask(_ text: String) async -> Bool {
        let question = String(text.trimmingCharacters(in: .whitespacesAndNewlines).prefix(240))
        guard !busy, activeScene, !question.isEmpty else { return false }
        busy = true
        defer { busy = false }
        cancelInput()
        cancelSpeech()
        do {
            let answer = try await api.ask(question, language: language, dialogue: dialogue)
            reply = answer
            dialogue = Array((dialogue + [[question, String(answer.prefix(180))]]).suffix(2))
            banner = ""
            return true
        } catch {
            banner = error.localizedDescription
            return false
        }
    }

    @discardableResult
    func submit(_ text: String, orderId: String? = nil, at: Date? = nil) async -> Bool {
        guard !busy, activeScene else { return false }
        busy = true
        version += 1
        defer { busy = false }
        do {
            let result = try await api.command(text, orderId: orderId, at: at)
            reply = result.text
            if let speech = result.speech, activeScene { say(speech) }
            if let updated = try? await api.state() { apply(updated) }
            if orderId != nil, result.text == "Заказ уже недоступен." {
                banner = result.text
                return false
            }
            banner = ""
            return true
        } catch {
            banner = error.localizedDescription
            return false
        }
    }

    func toggleRecording() {
        guard language == .russian else { return }
        switch voiceState {
        case .recording:
            audio.finishRecording()
        case .transcribing, .permission:
            cancelInput()
        case .reply, .idle:
            cancelSpeech()
            transcript = ""
            caption = "Подключаю микрофон…"
            voiceState = .permission
            voiceTask = Task {
                let allowed = await audio.requestPermission()
                guard !Task.isCancelled, activeScene else { return }
                guard allowed else {
                    caption = "Разрешите микрофон в настройках iPhone."
                    voiceState = .idle
                    return
                }
                do {
                    voiceState = .recording
                    try audio.record()
                } catch {
                    caption = "Не удалось включить микрофон."
                    audio.deactivate()
                    voiceState = .idle
                }
            }
        }
    }

    func sceneIsActive(_ value: Bool) {
        activeScene = value
        if !value {
            cancelInput()
            cancelSpeech()
            audio.deactivate()
        }
    }

    func cancelInput() {
        voiceTask?.cancel()
        voiceTask = nil
        audio.discardRecording()
        if voiceState != .reply {
            voiceState = .idle
            caption = ""
        }
    }

    func exportLog() async {
        guard let data = try? await api.exportLog() else {
            banner = "Не удалось скачать журнал."
            return
        }
        do {
            let address = FileManager.default.temporaryDirectory.appendingPathComponent("log.csv")
            try data.write(to: address, options: [.atomic, .completeFileProtection])
            logFile = address
        } catch {
            banner = "Не удалось сохранить журнал."
        }
    }

    private func update(_ call: () async throws -> DriverState) async {
        guard !busy else { return }
        busy = true
        version += 1
        defer { busy = false }
        do {
            apply(try await call())
            banner = ""
        } catch {
            banner = error.localizedDescription
        }
    }

    private func apply(_ projection: DriverState) {
        if state?.history != projection.history || state?.shift.shiftId != projection.shift.shiftId {
            logFile = nil
        }
        state = projection
        guard activeScene, voiceState == .idle,
              let newest = projection.speech.last, !heard.contains(newest.id) else { return }
        for older in projection.speech.dropLast() { heard.insert(older.id) }
        say(newest)
    }

    private func transcribe(_ wav: Data, at: Date) {
        audio.deactivate()
        voiceState = .transcribing
        caption = "Распознаю речь…"
        voiceTask = Task {
            do {
                let text = try await api.transcribe(wav).trimmingCharacters(in: .whitespacesAndNewlines)
                guard !Task.isCancelled, activeScene else { return }
                voiceState = .idle
                guard !text.isEmpty else {
                    caption = "Речь не распознана. Повторите фразу."
                    return
                }
                transcript = text
                caption = "Распознано"
                if busy {
                    caption = "Дождитесь окончания предыдущей команды."
                    return
                }
                await submit(text, at: at)
            } catch {
                guard !Task.isCancelled else { return }
                caption = error.localizedDescription
                voiceState = .idle
            }
        }
    }

    private func say(_ speech: DriverSpeech) {
        if heard.count > 512 { heard.removeAll(keepingCapacity: true) }
        guard heard.insert(speech.id).inserted, sound, activeScene, language == .russian else { return }
        cancelSpeech()
        audio.discardRecording()
        voiceState = .reply
        playbackTask = Task {
            do {
                let bytes = try await api.synthesize(speech.text)
                guard try await api.checkSpeech(speech.id), !Task.isCancelled, activeScene else {
                    if !Task.isCancelled { voiceState = .idle }
                    return
                }
                try audio.play(bytes, started: { [api] startedAt in
                    Task { try? await api.speechStarted(speech.id, at: startedAt) }
                }, finished: { [weak self] heard in
                    self?.audio.deactivate()
                    self?.voiceState = .idle
                    if !heard { self?.banner = "Не удалось озвучить ответ." }
                })
            } catch {
                guard !Task.isCancelled else { return }
                voiceState = .idle
                banner = "Озвучивание недоступно."
            }
        }
    }

    private func cancelSpeech() {
        playbackTask?.cancel()
        playbackTask = nil
        audio.stopPlayback()
        if voiceState == .reply { voiceState = .idle }
    }
}
