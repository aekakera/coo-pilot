import Foundation

struct DriverState: Decodable {
    struct Shift: Decodable {
        let shiftId: String
        let demo: Bool?
    }

    struct Stats: Decodable {
        let completed: Int
        let earnings: Int?
    }

    struct Preferences: Decodable {
        let minFare: Int?
        let maxPickupKm: Double?
    }

    let shift: Shift
    let now: String
    let playing: Bool
    let progress: Double
    let orders: [DriverOrder]
    let notifications: [DriverOrder]
    let demand: [DriverDemand]
    let recommendation: DriverOrder?
    let history: [DriverEvent]
    let speech: [DriverSpeech]
    let stats: Stats
    let profile: Preferences
}

struct DriverOrder: Decodable, Identifiable {
    let orderId: String
    let fromZone: String?
    let toZone: String?
    let price: Int
    let bid: Int?
    let pickupM: Int?
    let tripDistanceM: Int?
    let tripDurationS: Int?
    let decision: String?
    let reasons: [String]
    let pickupLat: Double?
    let pickupLon: Double?
    let destinationLat: Double?
    let destinationLon: Double?

    var id: String { orderId }
}

struct DriverEvent: Decodable, Equatable {
    let ts: String
    let text: String
    let speaker: String
    let realTs: String?
}

struct DriverDemand: Decodable, Identifiable {
    let zone: String
    let orders: Int?
    var id: String { zone }
}

struct DriverSpeech: Decodable {
    let id: String
    let text: String
}

struct DriverReply: Decodable {
    let text: String
    let speech: DriverSpeech?
}

struct CopilotConnection: Decodable {
    let status: String
    let model: String?
}

actor DriveAPI {
    private struct Action: Encodable { let action: String }
    private struct Command: Encodable { let text: String; let orderId: String?; let realTs: String? }
    private struct SpeechBody: Encodable { let text: String; let lang = "ru" }
    private struct Start: Encodable { let realTs: String }
    private struct Validity: Decodable { let valid: Bool }
    private struct Transcript: Decodable { let text: String }
    private struct Failure: Decodable { let detail: String }
    private struct CopilotQuestion: Encodable {
        let text: String
        let facts = ""
        let dialogue: [[String]]
        let language: DriverLanguage
    }
    private struct CopilotAnswer: Decodable { let answer: String }
    private struct Profile: Encodable {
        let minFare: Int
        let maxPickupKm: Double?

        enum CodingKeys: String, CodingKey { case minFare, maxPickupKm }

        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(minFare, forKey: .minFare)
            try values.encode(maxPickupKm, forKey: .maxPickupKm)
        }
    }

    private let origin: URL
    private let session: URLSession
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    init() {
        let configured = Bundle.main.object(forInfoDictionaryKey: "DriveServerURL") as? String
        if let configured, let url = URL(string: configured), url.scheme == "https", url.host != nil {
            origin = url
        } else {
            origin = URL(string: "https://drive-copilot.onrender.com")!
        }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = true
        configuration.httpCookieAcceptPolicy = .always
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 20
        session = URLSession(configuration: configuration)
        encoder.keyEncodingStrategy = .convertToSnakeCase
        decoder.keyDecodingStrategy = .convertFromSnakeCase
    }

    func state() async throws -> DriverState {
        try await decode(DriverState.self, "state")
    }

    func playback(_ action: String) async throws -> DriverState {
        try await post(DriverState.self, "playback", Action(action: action))
    }

    func command(_ text: String, orderId: String?, at: Date?) async throws -> DriverReply {
        try await post(DriverReply.self, "command", Command(text: text, orderId: orderId, realTs: at.map(Self.timestamp)))
    }

    func ask(_ text: String, language: DriverLanguage, dialogue: [[String]]) async throws -> String {
        try await post(CopilotAnswer.self, "coo/question",
                       CopilotQuestion(text: text, dialogue: dialogue, language: language)).answer
    }

    func copilotConnection() async throws -> CopilotConnection {
        try await decode(CopilotConnection.self, "agent/status")
    }

    func preferences(minFare: Int, maxPickupKm: Double?) async throws -> DriverState {
        try await post(DriverState.self, "profile", Profile(minFare: minFare, maxPickupKm: maxPickupKm))
    }

    func transcribe(_ wav: Data) async throws -> String {
        let boundary = UUID().uuidString
        let start = "--\(boundary)\r\nContent-Disposition: form-data; name=\"lang\"\r\n\r\nru\r\n"
            + "--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\n"
            + "Content-Type: audio/wav\r\n\r\n"
        var body = Data(start.utf8)
        body.append(wav)
        body.append(Data("\r\n--\(boundary)--\r\n".utf8))
        return try await decode(Transcript.self, "transcribe", body: body,
                                contentType: "multipart/form-data; boundary=\(boundary)").text
    }

    func synthesize(_ text: String) async throws -> Data {
        try await request("tts", body: encoder.encode(SpeechBody(text: text)))
    }

    func checkSpeech(_ id: String) async throws -> Bool {
        try await post(Validity.self, "speech/\(id)/check", Action(action: "check")).valid
    }

    func speechStarted(_ id: String, at: Date) async throws {
        _ = try await request("speech/\(id)/start", body: encoder.encode(Start(realTs: Self.timestamp(at))))
    }

    func exportLog() async throws -> Data {
        try await request("log.csv")
    }

    private func post<Result: Decodable, Body: Encodable>(_ result: Result.Type, _ path: String, _ payload: Body) async throws -> Result {
        try await decode(result, path, body: encoder.encode(payload))
    }

    private func decode<Result: Decodable>(_ result: Result.Type, _ path: String, body: Data? = nil,
                                           contentType: String = "application/json") async throws -> Result {
        do {
            let data = try await request(path, body: body, contentType: contentType)
            return try decoder.decode(result, from: data)
        } catch is DecodingError {
            throw APIError("Сервер вернул данные в неизвестном формате.")
        }
    }

    private func request(_ path: String, body: Data? = nil, contentType: String = "application/json") async throws -> Data {
        var url = origin.appendingPathComponent("api")
        for component in path.split(separator: "/") {
            url.appendPathComponent(String(component))
        }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        if let body {
            request.httpMethod = "POST"
            request.httpBody = body
            request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }
        let (data, raw) = try await session.data(for: request)
        guard let response = raw as? HTTPURLResponse else { throw APIError("Сервер недоступен.") }
        guard (200..<300).contains(response.statusCode) else {
            let failure = try? decoder.decode(Failure.self, from: data)
            throw APIError(failure?.detail ?? "Запрос завершился с ошибкой \(response.statusCode).")
        }
        return data
    }

    private static func timestamp(_ date: Date) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter.string(from: date)
    }
}

struct APIError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
