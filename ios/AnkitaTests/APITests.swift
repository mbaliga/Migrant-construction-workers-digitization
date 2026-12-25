import XCTest
@testable import Ankita

/// The real client against the sample people, and against answers shaped like the server's.
final class APITests: XCTestCase {
    private var folder: URL!
    override func setUp() { folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString) }
    override func tearDown() { try? FileManager.default.removeItem(at: folder) }

    private func client(_ t: Transport, _ store: SessionStore = MemoryStore()) -> AnkitaAPI {
        AnkitaAPI(base: SampleServer.base, transport: t, store: store, cache: AnswerCache(folder: folder))
    }

    private func signedIn() async throws -> (AnkitaAPI, SampleServer, MemoryStore) {
        let server = SampleServer(delay: .zero), store = MemoryStore(), api = client(server, store)
        try await api.requestCode(phone: "+91" + SampleServer.phone)
        let isWorker = try await api.signIn(phone: "+91" + SampleServer.phone, code: SampleServer.code)
        XCTAssertTrue(isWorker)
        return (api, server, store)
    }

    private func refused(_ status: Int, _ action: () async throws -> Void, line: UInt = #line) async {
        do { try await action(); XCTFail("should be refused", line: line) } catch APIError.refused(let s, _) { XCTAssertEqual(s, status, line: line) } catch { XCTFail("\(error)", line: line) }
    }

    func testWrongCodeAndRealNumbersAreRefusedInATrial() async throws {
        let store = MemoryStore(), api = client(SampleServer(delay: .zero), store)
        await refused(401) { _ = try await api.signIn(phone: "+916000000000", code: "000000") }
        await refused(401) { _ = try await api.signIn(phone: "+919876543210", code: SampleServer.code) }
        XCTAssertNil(store.session)
        XCTAssertEqual(APIError.line(APIError.refused(status: 401, code: "invalid_otp")), "e_code")
    }

    func testEverySampleWorkerOpensEveryScreen() async throws {
        for n in 0..<10 {
            let api = client(SampleServer(delay: .zero))
            _ = try await api.signIn(phone: "+91600000000\(n)", code: SampleServer.code)
            let schemes = try await api.schemes().value
            XCTAssertEqual(schemes.count, 10) // the same as on the website
            XCTAssertTrue(schemes.allSatisfy { $0.checkedAmount == nil }, "no sample may show an amount")
            let worker = try await api.worker().value
            XCTAssertTrue(worker.fullName.hasSuffix("Sample"))
            _ = try await (api.card(), api.family(), api.nominees(), api.claims(), api.consents(), api.record())
        }
    }

    func testSharedPhoneAsksWhichCard() async throws {
        let api = client(SampleServer(delay: .zero)), phone = "+91" + SampleServer.sharedPhone
        var ticket = ""
        do { _ = try await api.signIn(phone: phone, code: SampleServer.code); XCTFail("must ask") } catch APIError.whichWorker(let t) { ticket = t }
        await refused(401) { _ = try await api.signIn(ticket: ticket, lastDigits: "9999") }
        XCTAssertEqual(APIError.line(APIError.refused(status: 401, code: "wrong_digits")), "e_last")
        let isWorker = try await api.signIn(ticket: ticket, lastDigits: "1202")
        XCTAssertTrue(isWorker)
        let number = try await api.record().value.registrationNo
        XCTAssertEqual(number, "SAMPLE/HYD/1202")
        do { try await api.resetPin(phone: phone, code: SampleServer.code, pin: "7391"); XCTFail("must ask") } catch APIError.whichWorker {}
    }

    func testWithoutAPhone() async throws {
        let api = client(SampleServer(delay: .zero))
        await refused(401) { _ = try await api.signIn(staffCode: "AAAAA-AAAAA") }
        let byCode = try await api.signIn(staffCode: "k7m2q 9xh4p")
        XCTAssertTrue(byCode)
        try await api.setPin("7391")
        let byCard = try await api.signIn(card: "sample/hyd/0004", pin: "7391")
        XCTAssertTrue(byCard)
        do { _ = try await api.signIn(card: "SAMPLE/HYD/0004", pin: "0000"); XCTFail("wrong PIN") } catch { XCTAssertEqual(APIError.line(error), "e_reg") }
    }

    func testExpiredTokenIsRenewedOnceForAllScreens() async throws {
        let (api, server, store) = try await signedIn()
        let before = store.session
        await server.expireToken()
        async let a = api.schemes(), b = api.worker(), c = api.claims()
        _ = try await (a, b, c) // the refresh token works once: two renewals would sign the worker out
        XCTAssertNotNil(store.session)
        XCTAssertNotEqual(store.session, before)
    }

    func testEndedSignInRemovesEverything() async throws {
        let (api, server, store) = try await signedIn()
        _ = try await api.worker()
        let told = expectation(description: "told")
        await api.whenSignedOut { told.fulfill() }
        await server.expireToken()
        store.session?.refreshToken = "stolen"
        do { _ = try await api.worker(); XCTFail("signed in") } catch { XCTAssertEqual(error as? APIError, .signedOut) }
        await fulfillment(of: [told], timeout: 2)
        XCTAssertNil(store.session)
        XCTAssertNil(store.workerId)
        XCTAssertFalse(FileManager.default.fileExists(atPath: folder.path))
    }

    func testWithoutSignalShowsWhatWasSaved() async throws {
        let (api, server, _) = try await signedIn()
        let first = try await api.schemes()
        XCTAssertFalse(first.isSaved)
        await server.setOffline(true)
        let saved = try await api.schemes()
        XCTAssertTrue(saved.isSaved)
        XCTAssertEqual(saved.value, first.value)
        do { _ = try await api.family(); XCTFail("nothing was saved") } catch { XCTAssertEqual(error as? APIError, .offline) }
        await api.signOut() // without signal the phone is still emptied
        XCTAssertFalse(FileManager.default.fileExists(atPath: folder.path))
    }

    /// Nothing is deleted without the worker's own yes, and they can take it back.
    func testDeletingNeedsTheWorkersOwnYes() async throws {
        let (api, _, _) = try await signedIn()
        let quiet = try await api.erasure()
        XCTAssertEqual(quiet, Erasure(open: false, youConfirmed: false, staffConfirmed: false))
        let yes = try await api.answerErasure(yes: true)
        XCTAssertTrue(yes.open && yes.youConfirmed && !yes.isWaitingForWorker)
        _ = try await api.record() // still there: two more people have to agree
        let no = try await api.answerErasure(yes: false)
        XCTAssertEqual(no, quiet)

        let other = client(SampleServer(delay: .zero))
        _ = try await other.signIn(phone: "+91" + SampleServer.askedPhone, code: SampleServer.code)
        let asked = try await other.erasure()
        XCTAssertEqual(asked?.isWaitingForWorker, true)
    }

    func testNumberOfStaffHasNoWorkersCard() async throws {
        let store = MemoryStore(), api = client(SampleServer(delay: .zero), store), phone = "+91" + SampleServer.staffPhone
        await refused(401) { _ = try await api.signIn(phone: phone, code: "000000") } // a wrong code says nothing about the number
        await refused(403) { _ = try await api.signIn(phone: phone, code: SampleServer.code) }
        XCTAssertEqual(APIError.line(APIError.refused(status: 403, code: "no_worker_record")), "e_no_record")
        XCTAssertNil(store.session)
    }

    func testClaimNomineeConsentAndDetails() async throws {
        let (api, _, _) = try await signedIn()
        await refused(422) { _ = try await api.startClaim("FUNERAL_EXPENSES") } // the family's, after the worker's death
        let claim = try await api.startClaim("HOSPITAL")
        XCTAssertEqual(claim.status, "draft")
        let chip = try await api.schemes().value.first { $0.schemeCode == "HOSPITAL" }
        XCTAssertEqual(chip?.stateChip, "claim_in_progress")
        await refused(422) { _ = try await api.startClaim("HOSPITAL") }

        let old = try await api.nominees().value
        let new = [NomineeDraft(name: "Asha", relation: .daughter, share: "33.33", age: "12", guardian: "Raju"), NomineeDraft(name: "Kiran", relation: .son, share: "66.67", age: "20")].compactMap(\.input)
        try await api.replaceNominees(new, version: old.version)
        let now = try await api.nominees().value
        XCTAssertEqual(now.nominees.map(\.sharePercent), [33.33, 66.67])
        await refused(409) { try await api.replaceNominees(new, version: old.version) }

        let track = try await api.consents().first { $0.purpose == "benefit_tracking" }!
        try await api.stop(track)
        let none = try await api.schemes().value
        XCTAssertTrue(!none.isEmpty && none.allSatisfy { $0.reasonCode == "paused" && SchemeState($0) == .unknown })
        try await api.sayYes("benefit_tracking", notice: ConsentNotice.shared.version)
        let back = try await api.schemes().value
        XCTAssertTrue(back.contains { $0.stateChip == "active" || $0.stateChip == "renewal_due" })

        let worker = try await api.worker().value
        try await api.change(WorkerChange(presentAddress: "New camp"), version: worker.version)
        let changed = try await api.worker().value
        XCTAssertEqual(changed.presentAddress, "New camp")
        XCTAssertEqual(changed.bankAccount, worker.bankAccount)
    }

    /// What goes over the wire, against docs/openapi.yaml: names in snake_case, the version in If-Match, unchanged fields left out.
    func testRequestsAreShapedForTheServer() async throws {
        let wire = Recorder(), store = MemoryStore()
        store.session = Session(accessToken: "tok", refreshToken: "r", role: "worker")
        store.workerId = "w-1"
        let api = client(wire, store)
        await api.use(.kn)
        wire.reply = #"{"worker":{"id":"w-1","region_id":"r","status":"active","version":4,"full_name":"A","aadhaar_last4":"1234","a_new_field":true}}"#
        try await api.change(WorkerChange(presentAddress: "X", bankAccount: "12"), version: 3)
        let r = try XCTUnwrap(wire.last)
        XCTAssertEqual(r.httpMethod, "PATCH")
        XCTAssertEqual(r.url?.path, "/v1/workers/w-1")
        XCTAssertEqual(r.value(forHTTPHeaderField: "If-Match"), "\"3\"")
        XCTAssertEqual(r.value(forHTTPHeaderField: "Authorization"), "Bearer tok")
        XCTAssertEqual(r.value(forHTTPHeaderField: "Accept-Language"), "kn, en;q=0.5")
        XCTAssertEqual(String(data: r.httpBody!, encoding: .utf8), #"{"bank_account":"12","present_address":"X"}"#)

        wire.reply = #"{"items":[{"id":"c","worker_id":"w-1","scheme_id":"s","scheme_code":"PENSION","claimant_type":"worker","status":"paid","version":1,"board_ref_no":"B7"}],"limit":50,"offset":0,"has_more":false}"#
        let claims = try await api.claims().value
        XCTAssertEqual(claims.first?.boardRefNo, "B7")
        XCTAssertEqual(wire.last?.url?.query, "limit=50&worker_id=w-1")
        XCTAssertNil(wire.last?.httpBody)

        wire.reply = #"{"worker_id":"w-1","masked":false,"name":"A","registration_no":"R1","card_status":"approved","card_received":"unknown","is_renewal":false,"camps":[{"date":"2025-08-01","district":"D","mandal":"M","site":"S"},{"district":"D"}],"updated_at":"2026-12-23T00:00:00Z"}"#
        let record = try await api.record().value
        XCTAssertEqual(wire.last?.url?.path, "/v1/me/record")
        XCTAssertEqual(record.camps.map(\.place), ["S, M, D", "D"])

        wire.reply = #"{"status":409,"code":"worker_choice_needed","choice_ticket":"t-9","expires_in":300}"#
        wire.status = 409
        do { _ = try await api.signIn(phone: "+916000009001", code: "123456"); XCTFail("must ask") } catch { XCTAssertEqual(error as? APIError, .whichWorker(ticket: "t-9")) }
        wire.status = 401
        wire.reply = #"{"status":401,"code":"wrong_digits"}"#
        do { _ = try await api.signIn(ticket: "t-9", lastDigits: "1234"); XCTFail("wrong") } catch {}
        XCTAssertEqual(String(data: wire.last!.httpBody!, encoding: .utf8), #"{"choice_ticket":"t-9","last_digits":"1234"}"#)
        wire.status = 200

        wire.reply = #"{"open":true,"you_confirmed":false,"staff_confirmed":true,"asked_at":"2026-12-23T00:00:00Z"}"#
        let asked = try await api.erasure()
        XCTAssertEqual(asked, Erasure(open: true, youConfirmed: false, staffConfirmed: true))
        _ = try await api.answerErasure(yes: false)
        XCTAssertEqual(wire.last?.httpMethod, "DELETE")
        _ = try await api.answerErasure(yes: true)
        XCTAssertEqual(wire.last?.httpMethod, "POST")
        XCTAssertEqual(wire.last?.url?.path, "/v1/me/erasure")
        wire.status = 404 // a server that does not know this yet
        let none = try await api.erasure()
        XCTAssertNil(none)
        wire.status = 200

        wire.reply = "" // 202 and 204 have no body
        try await api.requestCode(phone: "+916000000000")
        XCTAssertNil(wire.last?.value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual(String(data: wire.last!.httpBody!, encoding: .utf8), #"{"phone":"+916000000000","purpose":"login"}"#)
    }

    func testKeychainKeepsAndForgets() {
        let service = "test." + UUID().uuidString
        let a = KeychainStore(service: service)
        a.session = Session(accessToken: "a", refreshToken: "b", role: "worker")
        a.workerId = "w"
        let b = KeychainStore(service: service)
        XCTAssertEqual(b.session, a.session)
        XCTAssertEqual(b.workerId, "w")
        b.session = nil
        XCTAssertNil(KeychainStore(service: service).session)
        // a deleted and re-installed app starts empty, though the Keychain survives
        UserDefaults.standard.removeObject(forKey: "installed." + service)
        XCTAssertNil(KeychainStore(service: service).workerId)
    }
}

private final class Recorder: Transport, @unchecked Sendable {
    var last: URLRequest?
    var reply = ""
    var status = 200
    func send(_ r: URLRequest) async throws -> (Data, HTTPURLResponse) {
        last = r
        return (Data(reply.utf8), HTTPURLResponse(url: r.url!, statusCode: status, httpVersion: nil, headerFields: nil)!)
    }
}
