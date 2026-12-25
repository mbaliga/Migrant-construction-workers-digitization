import Foundation

/// Carries one request and brings back the answer: over the network, or from the sample people built into a trial app.
protocol Transport: Sendable {
    func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse)
}

struct NetworkTransport: Transport {
    private let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral // nothing about a worker is left in a shared web cache
        c.timeoutIntervalForRequest = 25
        c.urlCache = nil
        c.httpCookieStorage = nil
        return URLSession(configuration: c)
    }()

    func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        return (data, http)
    }
}

enum APIError: Error, Equatable {
    /// No connection or no answer in time.
    case offline
    /// The sign-in has ended; the worker signs in again.
    case signedOut
    /// The server said no. `code` is its stable reason.
    case refused(status: Int, code: String?)
    /// The code was right, and more than one worker uses this number. The ticket goes back with the last digits of the worker's own card.
    case whichWorker(ticket: String)

    /// No signal, or a server that is restarting: what was saved is still right.
    var isPassing: Bool {
        switch self {
        case .offline: true
        case let .refused(status, _): (500...599).contains(status) && status != 501
        default: false
        }
    }

    var isConflict: Bool { if case .refused(409, _) = self { true } else { false } }

    /// The line in Text/*.json that tells the worker. Nothing they typed is ever repeated.
    static func line(_ error: Error) -> String {
        switch error as? APIError {
        case .offline: "e_offline"
        case .signedOut: "e_session"
        case .whichWorker: "many_p"
        case let .refused(status, code):
            switch (status, code) {
            case (_, "invalid_card_or_pin"): "e_reg"
            case (_, "weak_pin"): "pin_simple"
            case (_, "wrong_digits"): "e_last"
            case (_, "more_digits_needed"): "e_whole"
            case (_, "invalid_code"): "e_staff"
            case (_, "no_worker_record"): "e_no_record"
            case (_, "too_many_tries"): "e_tries"
            case (401, _): "e_code"
            case (403, _): "e_forbidden"
            case (404, _): "e_missing"
            case (409, _): "e_conflict"
            case (400, _), (422, _): "e_check"
            case (423, _), (429, _): "e_wait"
            default: "e_general"
            }
        case nil: "e_general"
        }
    }
}

/// An answer, and whether it is only what the phone saved earlier.
struct Fetched<T> {
    var value: T
    var isSaved = false
}

/// The endpoints the worker app uses. Never logs a request or an answer: both carry personal details.
actor AnkitaAPI {
    private let base: URL
    private let transport: Transport
    private let store: SessionStore
    private let cache: AnswerCache
    private var language = Language.en
    private var refreshing: Task<Session?, Error>?
    /// A code from staff works once. When the answer gets lost on the way, the server takes the same code again from this phone, because it knows this word.
    private var attempt = UUID().uuidString
    private var onSignedOut: (@Sendable () -> Void)?

    init(base: URL, transport: Transport, store: SessionStore, cache: AnswerCache) {
        self.base = base
        self.transport = transport
        self.store = store
        self.cache = cache
    }

    func use(_ language: Language) { self.language = language }
    func whenSignedOut(_ action: @escaping @Sendable () -> Void) { onSignedOut = action }

    // MARK: signing in

    private struct Phone: Codable { var phone: String; var purpose: String? }
    private struct PhoneCode: Codable { var phone: String; var code: String }
    private struct PhonePin: Codable { var phone: String; var pin: String }
    private struct CardPin: Codable { var registrationNo: String; var pin: String }
    private struct Choice: Codable { var choiceTicket: String; var lastDigits: String?; var pin: String? }
    private struct StaffCode: Codable { var code: String; var attempt: String }
    private struct Pin: Codable { var pin: String; var refreshToken: String? }
    private struct PinReset: Codable { var phone: String; var code: String; var newPin: String }
    private struct Refresh: Codable { var refreshToken: String }

    func requestCode(phone: String, forNewPin: Bool = false) async throws {
        let _: Nothing = try await call("POST", "auth/worker/otp/request", json(Phone(phone: phone, purpose: forNewPin ? "pin_reset" : "login")), signedIn: false)
    }

    /// Returns false when the account is not a worker's. That person belongs in the staff app, so nothing is kept.
    func signIn(phone: String, code: String) async throws -> Bool {
        try await finish(call("POST", "auth/worker/otp/verify", json(PhoneCode(phone: phone, code: code)), signedIn: false))
    }

    func signIn(phone: String, pin: String) async throws -> Bool {
        try await finish(call("POST", "auth/worker/pin/login", json(PhonePin(phone: phone, pin: pin)), signedIn: false))
    }

    /// With the number on the labour card, for workers who share a phone or have none.
    func signIn(card: String, pin: String) async throws -> Bool {
        do {
            return try await finish(call("POST", "auth/worker/pin/login", json(CardPin(registrationNo: card, pin: pin)), signedIn: false))
        } catch APIError.refused(401, _) { throw APIError.refused(status: 401, code: "invalid_card_or_pin") }
    }

    /// After `whichWorker`: the last four or more digits of the card or receipt say which of them this is.
    func signIn(ticket: String, lastDigits: String, pin: String = "") async throws -> Bool {
        let choice = lastDigits.isEmpty && !pin.isEmpty ? Choice(choiceTicket: ticket, pin: pin) : Choice(choiceTicket: ticket, lastDigits: lastDigits)
        return try await finish(call("POST", "auth/worker/otp/choose", json(choice), signedIn: false))
    }

    /// A one-time code that Ankita's staff gave to a worker without a phone.
    func signIn(staffCode: String) async throws -> Bool {
        let done = try await finish(call("POST", "auth/worker/code/login", json(StaffCode(code: staffCode, attempt: attempt)), signedIn: false))
        attempt = UUID().uuidString
        return done
    }

    func setPin(_ pin: String) async throws {
        let _: Nothing = try await call("POST", "auth/worker/pin/set", json(Pin(pin: pin, refreshToken: store.session?.refreshToken)))
    }

    func resetPin(phone: String, code: String, pin: String) async throws {
        let _: Nothing = try await call("POST", "auth/worker/pin/reset", json(PinReset(phone: phone, code: code, newPin: pin)), signedIn: false)
    }

    private func finish(_ tokens: AuthTokens) async throws -> Bool {
        cache.clear()
        store.session = Session(accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, role: tokens.role)
        // the sign-in says whose it is: a second call could get lost, and a code from staff is spent by then
        if tokens.role == "worker", let subject = tokens.subject {
            store.workerId = subject
            return true
        }
        do {
            let me: Me = try await call("GET", "auth/me")
            guard me.role == "worker" else {
                await signOut()
                return false
            }
            store.workerId = me.sub
            return true
        } catch {
            forget()
            throw error
        }
    }

    /// Tells the server if it can, and removes everything from the phone either way.
    func signOut() async {
        if let refresh = store.session?.refreshToken {
            let _: Nothing? = try? await call("POST", "auth/logout", json(Refresh(refreshToken: refresh)))
        }
        forget()
    }

    private func forget() {
        store.session = nil
        store.workerId = nil
        cache.clear()
    }

    // MARK: the worker's own record

    private func me() throws -> String {
        guard let id = store.workerId else { throw APIError.signedOut }
        return id
    }

    func schemes() async throws -> Fetched<[SchemeChip]> { try await saved("schemes." + language.rawValue, "me/schemes") }
    func worker() async throws -> Fetched<WorkerDetail> { try await saved("worker", "workers/\(me())") }
    func record() async throws -> Fetched<WorkerRecord> { try await saved("record", "me/record") }
    func nominees() async throws -> Fetched<Nominees> { try await saved("nominees", "workers/\(me())/nominees") }
    func family() async throws -> Fetched<[Dependant]> { try await saved("family", "workers/\(me())/dependants") }

    /// The card that counts: the approved one whose date runs longest, or else the last one there was.
    func card() async throws -> Fetched<Enrollment?> {
        let all: Fetched<[Enrollment]> = try await saved("enrollments", "workers/\(me())/enrollments")
        return Fetched(value: all.value.max { ($0.status == "approved" ? 1 : 0, $0.validUntil ?? "") < ($1.status == "approved" ? 1 : 0, $1.validUntil ?? "") }, isSaved: all.isSaved)
    }

    /// The card, and whether a new form is on its way to the board already.
    func renewal() async throws -> Fetched<Renewal.Papers> {
        let card = try await card()
        let all: Fetched<[Enrollment]> = try await saved("enrollments", "workers/\(me())/enrollments")
        return Fetched(value: Renewal.Papers(card: card.value, waiting: ["submitted", "captured"].first { status in all.value.contains { $0.status == status } }), isSaved: card.isSaved || all.isSaved)
    }

    func change(_ fields: WorkerChange, version: Int) async throws {
        let _: WorkerSaved = try await call("PATCH", "workers/\(me())", json(fields), version: version)
    }

    func replaceNominees(_ people: [NomineeInput], version: Int) async throws {
        let _: Nominees = try await call("PUT", "workers/\(me())/nominees", json(NomineesInput(nominees: people)), version: version)
    }

    func consents() async throws -> [Consent] { try await call("GET", "workers/\(me())/consents") }

    /// `notice` is the version of the words the worker has just read or heard.
    func sayYes(_ purpose: String, notice: String) async throws {
        let body = ConsentInput(purpose: purpose, noticeVersion: notice, language: language.rawValue, method: "app_tap",
                                givenAt: ISO8601DateFormatter().string(from: Date()))
        let _: Consent = try await call("POST", "workers/\(me())/consents", json(body))
    }

    func stop(_ consent: Consent) async throws {
        let _: Nothing = try await call("POST", "workers/\(me())/consents/\(consent.id)/withdraw", json(Nothing()))
    }

    // MARK: deleting the record for good

    /// Nil when the server does not know this yet: the app then says nothing about it.
    func erasure() async throws -> Erasure? {
        do { return try await call("GET", "me/erasure") as Erasure } catch APIError.refused(404, _) { return nil }
    }

    /// Yes agrees to the open request, or makes one. No keeps the record and ends the request.
    func answerErasure(yes: Bool) async throws -> Erasure { try await call(yes ? "POST" : "DELETE", "me/erasure") }

    // MARK: claims

    func claims() async throws -> Fetched<[Claim]> {
        let page: Fetched<ClaimPage> = try await saved("claims", "claims", ["worker_id": me(), "limit": "50"])
        return Fetched(value: page.value.items, isSaved: page.isSaved)
    }

    func startClaim(_ schemeCode: String) async throws -> Claim {
        do {
            return try await call("POST", "claims", json(ClaimInput(workerId: me(), schemeCode: schemeCode)))
        } catch let refusal as APIError {
            // asked for already, perhaps a moment ago with the answer lost on the way: show it
            guard case .refused(_, "claim_exists") = refusal,
                  let there = try? await claims().value.first(where: { $0.schemeCode == schemeCode && $0.status != "paid" && $0.status != "rejected" }) else { throw refusal }
            return there
        }
    }

    // MARK: how a request goes out

    private func request(_ method: String, _ path: String, _ query: [String: String] = [:], body: Data? = nil, token: String? = nil, version: Int? = nil) -> URLRequest {
        var parts = URLComponents(url: base.appendingPathComponent("v1/" + path), resolvingAgainstBaseURL: false)!
        if !query.isEmpty { parts.queryItems = query.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) } }
        var r = URLRequest(url: parts.url!)
        r.httpMethod = method
        r.httpBody = body
        r.setValue("application/json, application/problem+json", forHTTPHeaderField: "Accept")
        r.setValue(language.acceptLanguage, forHTTPHeaderField: "Accept-Language")
        r.setValue("ankita-worker-ios/\(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0")", forHTTPHeaderField: "User-Agent")
        if body != nil { r.setValue("application/json", forHTTPHeaderField: "Content-Type") }
        if let token { r.setValue("Bearer " + token, forHTTPHeaderField: "Authorization") }
        if let version { r.setValue("\"\(version)\"", forHTTPHeaderField: "If-Match") }
        return r
    }

    private func carry(_ r: URLRequest) async throws -> (Data, HTTPURLResponse) {
        do { return try await transport.send(r) } catch let e as URLError {
            if e.code == .cancelled { throw CancellationError() }
            throw APIError.offline
        }
    }

    private func json(_ value: some Encodable) throws -> Data { try Wire.encoder.encode(value) }

    private func call<Answer: Decodable>(_ method: String, _ path: String, _ body: Data? = nil, signedIn: Bool = true, version: Int? = nil) async throws -> Answer {
        let (answer, http) = try await signedIn
            ? authorised { self.request(method, path, body: body, token: $0, version: version) }
            : carry(request(method, path, body: body))
        try check(http, answer)
        if Answer.self == Nothing.self { return Nothing() as! Answer }
        return try Wire.decoder.decode(Answer.self, from: answer)
    }

    /// GET that keeps the last good answer: asks "has it changed?", and without signal shows what was saved.
    private func saved<Answer: Decodable>(_ key: String, _ path: String, _ query: [String: String] = [:]) async throws -> Fetched<Answer> {
        let old = cache.get(key)
        do {
            let (data, http) = try await authorised {
                var r = self.request("GET", path, query, token: $0)
                if let etag = old?.etag { r.setValue(etag, forHTTPHeaderField: "If-None-Match") }
                return r
            }
            if http.statusCode == 304, let old { return Fetched(value: try Wire.decoder.decode(Answer.self, from: old.body)) }
            try check(http, data)
            let value = try Wire.decoder.decode(Answer.self, from: data)
            cache.put(key, .init(etag: http.value(forHTTPHeaderField: "ETag"), body: data))
            return Fetched(value: value)
        } catch let trouble as APIError where trouble.isPassing {
            guard let old, let value = try? Wire.decoder.decode(Answer.self, from: old.body) else { throw trouble }
            return Fetched(value: value, isSaved: true)
        }
    }

    private func check(_ http: HTTPURLResponse, _ data: Data) throws {
        guard !(200..<300).contains(http.statusCode) else { return }
        let problem = try? Wire.decoder.decode(Problem.self, from: data)
        if problem?.code == "worker_choice_needed", let ticket = problem?.choiceTicket { throw APIError.whichWorker(ticket: ticket) }
        throw APIError.refused(status: http.statusCode, code: problem?.code)
    }

    /// Sends with the current token. On 401 it renews the token once and tries again; if that is refused, the worker has to sign in again.
    private func authorised(_ make: (String) -> URLRequest) async throws -> (Data, HTTPURLResponse) {
        guard let session = store.session else { throw APIError.signedOut }
        let first = try await carry(make(session.accessToken))
        guard first.1.statusCode == 401 else { return first }
        guard let fresh = try await renew(after: session) else {
            forget()
            onSignedOut?()
            throw APIError.signedOut
        }
        return try await carry(make(fresh.accessToken))
    }

    /// The refresh token works once, so several screens that find the old token expired at the same moment share one renewal.
    private func renew(after used: Session) async throws -> Session? {
        if let now = store.session, now.accessToken != used.accessToken { return now }
        if let running = refreshing { return try await running.value }
        guard let refresh = used.refreshToken else { return nil }
        let task = Task { () throws -> Session? in
            let (data, http) = try await self.carry(self.request("POST", "auth/refresh", body: self.json(Refresh(refreshToken: refresh))))
            if http.statusCode >= 500 { throw APIError.refused(status: http.statusCode, code: nil) } // the server is unwell: keep the sign-in
            guard http.statusCode == 200, let t = try? Wire.decoder.decode(AuthTokens.self, from: data) else { return nil }
            return Session(accessToken: t.accessToken, refreshToken: t.refreshToken, role: t.role)
        }
        refreshing = task
        defer { refreshing = nil }
        let fresh = try await task.value
        if let fresh { store.session = fresh }
        return fresh
    }
}
