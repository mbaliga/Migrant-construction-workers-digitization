import Foundation

// What the server sends and takes (docs/openapi.yaml). Names are camelCase here and snake_case on the wire. Anything the app can live
// without is optional, so a field the server adds or leaves out never stops a screen from opening.

struct Session: Codable, Equatable {
    var accessToken: String
    var refreshToken: String?
    var role: String
}

struct AuthTokens: Codable {
    var accessToken: String
    var refreshToken: String?
    var expiresIn: Int?
    var role: String
    /// Whose sign-in this is.
    var subject: String?
}

struct Me: Codable {
    var sub: String
    var role: String
}

struct SchemeChip: Codable, Identifiable, Hashable {
    var schemeCode: String
    var name: String
    var benefitType: String?
    var amountInr: Int?
    var amountIsPlaceholder: Bool?
    var needsVerification: Bool?
    var stateChip: String
    var state: String?
    var unlocksOn: String?
    var reason: String?
    var reasonCode: String?
    var renewalDueOn: String?
    var validUntil: String?
    var nomineeDisplay: [NomineeShare]?

    var id: String { schemeCode }

    /// The amount only once the NGO has checked it against the board's own notice. Until then the app says "ask the board".
    var checkedAmount: Int? {
        amountIsPlaceholder == false && needsVerification == false ? amountInr : nil
    }
}

struct NomineeShare: Codable, Hashable {
    var name: String
    var relation: String?
    var sharePercent: Double
}

struct WorkerDetail: Codable, Equatable {
    var id: String
    var status: String
    var version: Int
    var masked: Bool?
    var fullName: String
    var aadhaarLast4: String?
    var presentAddress: String?
    var bankAccount: String?
    var bankName: String?
    var ifsc: String?
    var preferredLanguage: String?
}

/// Only the fields a worker may change. A nil is not sent, so nothing else on the record is touched.
struct WorkerChange: Codable {
    var presentAddress: String?
    var bankAccount: String?
    var bankName: String?
    var ifsc: String?
    var preferredLanguage: String?
}

struct WorkerSaved: Codable { var worker: WorkerDetail }

struct Nominee: Codable, Identifiable, Hashable {
    var id: String
    var dependantId: String?
    var fullName: String
    var age: Int?
    var relation: String
    var sharePercent: Double
    var guardianName: String?
}

struct Nominees: Codable {
    var nominees: [Nominee]
    var version: Int
}

struct NomineeInput: Codable {
    var dependantId: String?
    var fullName: String
    var relation: String
    var age: Int?
    var sharePercent: Double
    var isMinor: Bool
    var guardianName: String?
}

struct NomineesInput: Codable { var nominees: [NomineeInput] }

struct Dependant: Codable, Identifiable, Hashable {
    var id: String
    var fullName: String
    var relation: String
    var ageAtCapture: Int?
    var isStudent: Bool?
    /// Today's age, from the day they were written down.
    var age: Int?
}

struct Enrollment: Codable, Identifiable, Hashable {
    var id: String
    var registrationNo: String?
    var validUntil: String?
    var renewalDueOn: String?
    var status: String
}

/// The worker's line in the NGO's own list: which camps they came to and what became of the labour card (docs/RECORDS.md).
struct WorkerRecord: Codable, Equatable {
    var name: String
    var registrationNo: String?
    var receiptNo: String?
    var cardStatus: String
    /// yes, no or unknown. Unknown means that nobody wrote it down, so the app says nothing then.
    var cardReceived: String
    var validUntil: String?
    var camps: [Camp]
}

struct Camp: Codable, Hashable {
    var date: String?
    var district: String?
    var mandal: String?
    var site: String?
}

/// Is the worker's record about to be deleted for good? Three people have to agree: the worker, a field tech and, last, an admin (docs/SIGN_IN.md).
struct Erasure: Codable, Equatable {
    /// Somebody has asked for it: the worker or our staff.
    var open: Bool
    var youConfirmed: Bool
    var staffConfirmed: Bool?
}

struct Consent: Codable, Identifiable, Hashable {
    var id: String
    var purpose: String
    var givenAt: String
    var withdrawnAt: String?
}

struct ConsentInput: Codable {
    var purpose: String
    var noticeVersion: String
    var language: String
    var method: String
    var givenAt: String
}

struct Claim: Codable, Identifiable, Hashable {
    var id: String
    var schemeCode: String
    var filedOn: String?
    var status: String
    var boardRefNo: String?
    /// What the board wrote, when it said no.
    var statusReason: String?
}

struct ClaimPage: Codable { var items: [Claim] }

struct ClaimInput: Codable {
    var workerId: String
    var schemeCode: String
    var claimantType = "worker"
}

struct Problem: Codable {
    var status: Int?
    var code: String?
    var currentVersion: Int?
    var choiceTicket: String?
}

struct Nothing: Codable {}

enum Wire {
    static let decoder: JSONDecoder = {
        let d = JSONDecoder()
        d.keyDecodingStrategy = .convertFromSnakeCase
        return d
    }()
    static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.keyEncodingStrategy = .convertToSnakeCase
        e.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return e
    }()
}
