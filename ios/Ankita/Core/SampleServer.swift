import Foundation

/// The trial app's own little server: made-up people, inside the phone, answering the same requests as the real one.
/// Nothing typed into a trial app leaves the phone. It goes back to fresh samples when the tester signs out.
actor SampleServer: Transport {
    static let phone = "6000000000"
    static let code = "123456"
    static let pin = "2580"
    /// The same made-up family phone as on the beta server: three workers use it, and the last digits of the card tell two of them apart here.
    static let sharedPhone = "6000009001"
    static let sharedDigits = ["1201", "1202"]
    static let cardNumber = "SAMPLE/HYD/0000"
    static let staffCode = "K7M2Q-9XH4P"
    /// A number that belongs to staff and to no worker.
    static let staffPhone = "6000009100"
    /// For this one, staff have already asked to delete the record.
    static let askedPhone = "6000000002"
    static let base = URL(string: "https://sample.invalid")!

    private struct State {
        var worker: WorkerDetail
        var schemes: [SchemeChip]
        var nominees: [Nominee]
        var nomineesVersion = 1
        var family: [Dependant]
        var cards: [Enrollment]
        var consents: [Consent]
        var claims: [Claim]
        var record: WorkerRecord
        var erasure = Erasure(open: false, youConfirmed: false, staffConfirmed: false)
    }

    private let now: @Sendable () -> Date
    private let delay: Duration
    private var state: State
    private var pin = SampleServer.pin
    /// Tests use these to act out an expired token and a lost signal.
    private(set) var goodToken = "sample-1"
    private var tokens = 1
    var isOffline = false

    init(delay: Duration = .milliseconds(250), now: @escaping @Sendable () -> Date = { Date() }) {
        self.delay = delay
        self.now = now
        state = SampleServer.person(0, now())
    }

    func setOffline(_ off: Bool) { isOffline = off }
    func expireToken() { goodToken = "expired" }

    func send(_ r: URLRequest) async throws -> (Data, HTTPURLResponse) {
        if delay > .zero { try await Task.sleep(for: delay) }
        if isOffline { throw URLError(.notConnectedToInternet) }
        let path = r.url!.path.replacingOccurrences(of: "/v1/", with: "")
        let (status, body) = answer(r.httpMethod ?? "GET", path, r)
        let http = HTTPURLResponse(url: r.url!, statusCode: status, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!
        return (body, http)
    }

    private func ok(_ value: some Encodable, _ status: Int = 200) -> (Int, Data) { (status, (try? Wire.encoder.encode(value)) ?? Data()) }
    private func no(_ status: Int, _ code: String) -> (Int, Data) { ok(Problem(status: status, code: code), status) }
    private func field(_ r: URLRequest, _ name: String) -> String {
        (r.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [String: Any])?[name] as? String ?? ""
    }
    private func body<T: Decodable>(_ r: URLRequest) -> T? { r.httpBody.flatMap { try? Wire.decoder.decode(T.self, from: $0) } }

    private func tokensNow() -> AuthTokens {
        tokens += 1
        goodToken = "sample-\(tokens)"
        return AuthTokens(accessToken: goodToken, refreshToken: "refresh-\(tokens)", expiresIn: 900, role: "worker", subject: state.worker.id)
    }

    /// 6000000000 to 6000000019 are sample people, as on the beta server. The last digit picks who.
    private func isSample(_ phone: String) -> Bool { phone.hasPrefix("+9160000000") && (Int(phone.suffix(2)) ?? 99) < 20 }

    /// Capitals, spaces and dashes do not matter in a card number or a staff code.
    private func plain(_ text: String) -> String { text.uppercased().filter { $0.isLetter || $0.isNumber } }

    private func choose() -> (Int, Data) { ok(Problem(status: 409, code: "worker_choice_needed", choiceTicket: "sample-ticket"), 409) }

    private func answer(_ method: String, _ path: String, _ r: URLRequest) -> (Int, Data) {
        let phone = field(r, "phone")
        switch (method, path) {
        case ("POST", "auth/worker/otp/request"): return ok(Nothing(), 202)
        case ("POST", "auth/worker/otp/choose"):
            let digits = field(r, "last_digits")
            guard let i = Self.sharedDigits.firstIndex(where: { digits.hasSuffix($0) }) else { return no(401, "wrong_digits") }
            state = Self.person([6, 4][i], now(), card: "SAMPLE/HYD/" + Self.sharedDigits[i])
            return ok(tokensNow())
        case ("POST", "auth/worker/code/login"):
            guard plain(field(r, "code")) == plain(Self.staffCode) else { return no(401, "invalid_code") }
            state = Self.person(8, now())
            return ok(tokensNow())
        case ("POST", "auth/worker/pin/login") where phone.isEmpty:
            let card = plain(field(r, "registration_no"))
            guard card.hasPrefix("SAMPLEHYD000"), let n = Int(card.suffix(1)), card.count == 13, field(r, "pin") == pin else { return no(401, "invalid_credentials") }
            state = Self.person(n, now())
            return ok(tokensNow())
        case ("POST", "auth/worker/otp/verify") where phone.hasSuffix(Self.sharedPhone), ("POST", "auth/worker/pin/reset") where phone.hasSuffix(Self.sharedPhone):
            return field(r, "code") == Self.code ? choose() : no(401, "invalid_otp")
        case ("POST", "auth/worker/otp/verify") where phone.hasSuffix(Self.staffPhone):
            return field(r, "code") == Self.code ? no(403, "no_worker_record") : no(401, "invalid_otp")
        case ("POST", "auth/worker/otp/verify"):
            guard isSample(phone), field(r, "code") == Self.code else { return no(401, "invalid_credentials") }
            state = Self.person(Int(phone.suffix(1)) ?? 0, now())
            return ok(tokensNow())
        case ("POST", "auth/worker/pin/login"):
            guard isSample(phone), field(r, "pin") == pin else { return no(401, "invalid_credentials") }
            state = Self.person(Int(phone.suffix(1)) ?? 0, now())
            return ok(tokensNow())
        case ("POST", "auth/worker/pin/reset"):
            guard isSample(phone), field(r, "code") == Self.code else { return no(401, "invalid_credentials") }
            pin = field(r, "new_pin")
            return (204, Data())
        case ("POST", "auth/refresh"):
            return field(r, "refresh_token") == "refresh-\(tokens)" ? ok(tokensNow()) : no(401, "invalid_token")
        default: break
        }
        guard r.value(forHTTPHeaderField: "Authorization") == "Bearer " + goodToken else { return no(401, "invalid_token") }

        let record = "workers/" + state.worker.id
        switch (method, path) {
        case ("POST", "auth/logout"):
            state = Self.person(0, now())
            pin = Self.pin
            return (204, Data())
        case ("POST", "auth/worker/pin/set"):
            pin = field(r, "pin")
            return (204, Data())
        case ("GET", "auth/me"): return ok(Me(sub: state.worker.id, role: "worker"))
        case ("GET", "me/schemes"): return ok(schemesNow())
        case ("GET", "me/record"): return ok(state.record)
        case ("GET", "me/erasure"): return ok(state.erasure)
        case ("POST", "me/erasure"): // nothing is ever deleted here: the admin's yes, the last of the three, does not come in a trial
            state.erasure.open = true
            state.erasure.youConfirmed = true
            return ok(state.erasure)
        case ("DELETE", "me/erasure"):
            state.erasure = Erasure(open: false, youConfirmed: false, staffConfirmed: false)
            return ok(state.erasure)
        case ("GET", record): return ok(state.worker)
        case ("PATCH", record):
            guard matches(r, state.worker.version) else { return no(409, "version_conflict") }
            guard let c: WorkerChange = body(r) else { return no(400, "malformed_json") }
            if let v = c.presentAddress { state.worker.presentAddress = v }
            if let v = c.bankAccount { state.worker.bankAccount = v }
            if let v = c.bankName { state.worker.bankName = v }
            if let v = c.ifsc { state.worker.ifsc = v }
            if let v = c.preferredLanguage { state.worker.preferredLanguage = v }
            state.worker.version += 1
            return ok(WorkerSaved(worker: state.worker))
        case ("GET", record + "/dependants"): return ok(state.family)
        case ("GET", record + "/enrollments"): return ok(state.cards)
        case ("GET", record + "/nominees"): return ok(Nominees(nominees: state.nominees, version: state.nomineesVersion))
        case ("PUT", record + "/nominees"):
            guard matches(r, state.nomineesVersion) else { return no(409, "version_conflict") }
            guard let new: NomineesInput = body(r), new.nominees.reduce(0, { $0 + Int(($1.sharePercent * 100).rounded()) }) == 10000 else { return no(422, "validation_failed") }
            state.nominees = new.nominees.map {
                Nominee(id: UUID().uuidString, dependantId: $0.dependantId, fullName: $0.fullName, age: $0.age, relation: $0.relation, sharePercent: $0.sharePercent, guardianName: $0.guardianName)
            }
            state.nomineesVersion += 1
            return ok(Nominees(nominees: state.nominees, version: state.nomineesVersion))
        case ("GET", record + "/consents"): return ok(state.consents)
        case ("POST", record + "/consents"):
            guard let c: ConsentInput = body(r) else { return no(400, "malformed_json") }
            let new = Consent(id: UUID().uuidString, purpose: c.purpose, givenAt: c.givenAt)
            state.consents.append(new)
            return ok(new, 201)
        case ("GET", "claims"): return ok(ClaimPage(items: state.claims))
        case ("POST", "claims"):
            guard let c: ClaimInput = body(r), let s = schemesNow().first(where: { $0.schemeCode == c.schemeCode }), SchemeState.canAsk(s) || SchemeLook.isForFamily(s.schemeCode) else { return no(422, "scheme_not_active") }
            guard !SchemeLook.isForFamily(c.schemeCode) else { return no(422, "death_benefit_requires_nominee_of_deceased") }
            let new = Claim(id: UUID().uuidString, schemeCode: c.schemeCode, status: "draft")
            state.claims.insert(new, at: 0)
            return ok(new, 201)
        default: break
        }
        let parts = path.split(separator: "/").map(String.init)
        if method == "POST", parts.count == 5, parts[2] == "consents", parts[4] == "withdraw", let i = state.consents.firstIndex(where: { $0.id == parts[3] }) {
            guard state.consents[i].purpose != "enrollment" else { return no(422, "consent_required") }
            state.consents[i].withdrawnAt = ISO8601DateFormatter().string(from: now())
            return ok(Nothing())
        }
        return no(404, "not_found")
    }

    private func matches(_ r: URLRequest, _ version: Int) -> Bool { r.value(forHTTPHeaderField: "If-Match") == "\"\(version)\"" }

    /// A claim that is open shows on its scheme, and stopping the reminders pauses them all, as on the server.
    private func schemesNow() -> [SchemeChip] {
        guard state.consents.contains(where: { $0.purpose == "benefit_tracking" && $0.withdrawnAt == nil }) else {
            return state.schemes.map { var s = $0; s.stateChip = "not_eligible"; s.reasonCode = "paused"; s.unlocksOn = nil; s.renewalDueOn = nil; return s }
        }
        let open = Set(state.claims.filter { !["paid", "rejected"].contains($0.status) }.map(\.schemeCode))
        let names = state.nominees.map { NomineeShare(name: $0.fullName, relation: $0.relation, sharePercent: $0.sharePercent) }
        return state.schemes.map { s in
            var s = s
            if open.contains(s.schemeCode) { s.stateChip = "claim_in_progress" }
            if s.schemeCode.hasPrefix("DEATH") || s.schemeCode.hasPrefix("FUNERAL") { s.nomineeDisplay = names }
            return s
        }
    }

    // MARK: the sample people

    private static func person(_ n: Int, _ now: Date, card: String? = nil) -> State {
        func day(_ d: Int) -> String { Day.today(plus: d, now: now) }
        let woman = n % 2 == 0
        let given = woman ? ["Lakshmi", "Sunita", "Radha", "Anjali", "Meena"][n / 2] : ["Ramesh", "Suresh", "Imran", "Bijay", "Murugan"][n / 2]
        // 1, 5 and 9 have a card that must be renewed; 3 and 7 have a new card that the board has not approved yet
        let due = n % 4 == 1, new = n % 4 == 3
        func scheme(_ code: String, _ type: String, _ chip: String, _ reason: String, opens: String? = nil) -> SchemeChip {
            SchemeChip(schemeCode: code, name: code.capitalized.replacingOccurrences(of: "_", with: " "), benefitType: type, amountInr: 11111, amountIsPlaceholder: true,
                       needsVerification: true, stateChip: chip, state: chip == "renewal_due" ? "active" : chip, unlocksOn: opens, reason: nil, reasonCode: reason,
                       renewalDueOn: due && chip == "renewal_due" ? day(-10) : nil, validUntil: new ? nil : day(due ? 20 : 310))
        }
        let wait = new ? "pending_approval" : "unlock_wait"
        func state(_ normal: String) -> String { new ? "not_eligible" : due && normal == "active" ? "renewal_due" : normal }
        let number = new ? nil : card ?? "SAMPLE/HYD/000\(n)", until = new ? nil : day(due ? 20 : 310)
        return State(
            worker: WorkerDetail(id: "0190a1b2-0000-7000-8000-00000000000\(n)", status: "active", version: 1, masked: false, fullName: given + " Sample", aadhaarLast4: "000\(n)",
                                 presentAddress: "Labour camp 2, Sample Site, Hyderabad", bankAccount: "00000000000\(n)", bankName: "Sample Bank", ifsc: "SBIN0000000", preferredLanguage: "en"),
            schemes: [
                scheme("DEATH_NATURAL", "cash", state("active"), new ? wait : "active"),
                scheme("DEATH_ACCIDENTAL", "cash", state("active"), new ? wait : "active"),
                scheme("FUNERAL_EXPENSES", "cash", state("active"), new ? wait : "active"),
                scheme("HOSPITAL", "cash", state("active"), new ? wait : "active"),
                scheme("DISABILITY", "cash", state("active"), new ? wait : "active"),
                scheme("DISABILITY_AIDS", "in-kind", state("active"), new ? wait : "active"),
                scheme("SKILL_TRAINING", "in-kind", state("active"), new ? wait : "active"),
                scheme("MATERNITY", "cash", state(woman ? "claimed" : "unlocks_on"), new ? wait : woman ? "claimed" : wait, opens: day(120)),
                scheme("MARRIAGE_ASSISTANCE", "cash", state("unlocks_on"), wait, opens: day(120)),
                scheme("PENSION", "cash", "not_eligible", "unlock_age"),
            ],
            nominees: new ? [] : [Nominee(id: "n1", dependantId: "d1", fullName: (woman ? "Raju" : "Kavita") + " Sample", age: 38, relation: "spouse", sharePercent: 100)],
            family: [
                Dependant(id: "d1", fullName: (woman ? "Raju" : "Kavita") + " Sample", relation: "spouse", ageAtCapture: 38),
                Dependant(id: "d2", fullName: "Asha Sample", relation: "daughter", ageAtCapture: 12, isStudent: true),
                Dependant(id: "d3", fullName: "Kiran Sample", relation: "son", ageAtCapture: 7, isStudent: true),
            ],
            cards: [Enrollment(id: "e1", registrationNo: number, validUntil: until, renewalDueOn: new ? nil : day(due ? -10 : 280),
                               status: new ? "submitted" : "approved")],
            consents: [Consent(id: "c1", purpose: "enrollment", givenAt: day(-55)), Consent(id: "c2", purpose: "benefit_tracking", givenAt: day(-55))],
            claims: new ? [] : [
                Claim(id: "k1", schemeCode: "DISABILITY", filedOn: day(-21), status: "under_review", boardRefNo: "SAMPLE-104"),
                Claim(id: "k2", schemeCode: woman ? "MATERNITY" : "HOSPITAL", filedOn: day(-210), status: "paid", boardRefNo: "SAMPLE-061"),
            ],
            // Handed over, not handed over, and nobody wrote it down: the three things the NGO's list can say
            record: WorkerRecord(name: given + " Sample", registrationNo: number, receiptNo: new ? "SAMPLE-R-000\(n)" : nil, cardStatus: new ? "waiting" : "approved",
                                 cardReceived: new ? "no" : ["yes", "no", "unknown"][n % 3], validUntil: until,
                                 camps: [Camp(date: day(-55), district: "Hyderabad", mandal: "Sample Mandal", site: "Sample Site"), Camp(district: "Vikarabad", mandal: "Sample Town")]),
            erasure: Erasure(open: n == 2, youConfirmed: false, staffConfirmed: n == 2))
    }
}
