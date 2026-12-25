import Foundation

/// The same checks the server makes (shared-model/ in this repository), so the phone can say what is wrong before anything is sent.
/// The server checks everything again.
enum Rules {
    /// 10 digits, or with 0, 91, +91 or 0091 in front; spaces, dashes, brackets and dots are ignored. Any script's digits are read.
    static func phone(_ raw: String) -> String? {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines).filter { !" -().\u{00a0}".contains($0) }
        let plus = text.hasPrefix("+")
        if plus { text.removeFirst() }
        guard let d = digits(text), !d.isEmpty else { return nil }
        let national: String
        switch d.count {
        case 12 where d.hasPrefix("91"): national = String(d.dropFirst(2))
        case _ where plus: return nil
        case 10: national = d
        case 11 where d.hasPrefix("0"): national = String(d.dropFirst())
        case 14 where d.hasPrefix("0091"): national = String(d.dropFirst(4))
        default: return nil
        }
        guard let first = national.first, "6789".contains(first) else { return nil }
        return "+91" + national
    }

    /// Nothing more is to come. Ten digits that begin with 91 may be the start of twelve.
    static func isWholePhone(_ raw: String) -> Bool { phone(raw).map { !$0.hasPrefix("+9191") || digits(raw)?.count != 10 } ?? false }

    /// Reads digits of any script as 0 to 9; nil if there is anything else in the text.
    static func digits(_ text: String) -> String? {
        var out = ""
        for scalar in text.unicodeScalars {
            guard scalar.properties.numericType == .decimal, let v = scalar.properties.numericValue else { return nil }
            out += String(Int(v))
        }
        return out
    }

    static func onlyDigits(_ text: String, max: Int) -> String {
        String(text.unicodeScalars.compactMap { s -> Character? in
            guard s.properties.numericType == .decimal, let v = s.properties.numericValue else { return nil }
            return Character(String(Int(v)))
        }.prefix(max))
    }

    /// What people choose most. The same list as on the server and in the Android app (docs/contracts/app/weak_pins.json).
    static let weakPins: Set<String> = [
        "0000", "1111", "2222", "3333", "4444", "5555", "6666", "7777", "8888", "9999", "1234", "4321", "0123", "3210",
        "1212", "1122", "1313", "2000", "2580", "0852", "6969", "1010", "2345", "5678", "6789", "9876", "1004", "1947",
    ]

    /// Four digits, and not one that is easy to guess.
    static func pinIsGood(_ pin: String) -> Bool {
        pin.count == 4 && pin.allSatisfy { ("0"..."9").contains($0) } && !weakPins.contains(pin)
    }

    static func ifsc(_ raw: String) -> String? {
        let t = raw.uppercased().filter { $0.isASCII && ($0.isLetter || $0.isNumber) }
        return t.range(of: "^[A-Z]{4}0[A-Z0-9]{6}$", options: .regularExpression) == nil ? nil : t
    }

    /// `33.33` -> 3333 hundredths, so shares add up exactly. More than two decimals, or anything else, is nil.
    /// A new account number, typed twice, or nothing at all. The server shows only the last digits of the old one, so nobody types into it.
    static func isAccountTyped(_ number: String, again: String) -> Bool {
        number.isEmpty || (number == again && (6...20).contains(number.count) && number.allSatisfy(\.isNumber))
    }

    static func lastDigits(_ shortened: String?) -> String? {
        let end = String((shortened ?? "").reversed().prefix { $0.isNumber }.prefix(4).reversed())
        return end.isEmpty ? nil : end
    }

    static func hundredths(_ text: String) -> Int? {
        var t = text.trimmingCharacters(in: .whitespaces)
        if t.hasSuffix("%") { t = String(t.dropLast()).trimmingCharacters(in: .whitespaces) }
        guard t.range(of: #"^[0-9]{1,3}(\.[0-9]{1,2})?$"#, options: .regularExpression) != nil else { return nil }
        let parts = t.split(separator: ".")
        let cents = parts.count > 1 ? Int(parts[1].padding(toLength: 2, withPad: "0", startingAt: 0))! : 0
        return Int(parts[0])! * 100 + cents
    }

    static func shareText(_ hundredths: Int) -> String {
        let whole = hundredths / 100, rest = hundredths % 100
        if rest == 0 { return String(whole) }
        return rest % 10 == 0 ? "\(whole).\(rest / 10)" : "\(whole)." + String(format: "%02d", rest)
    }

    static func shareText(_ percent: Double) -> String { shareText(Int((percent * 100).rounded())) }
}

struct NomineeDraft: Identifiable, Equatable {
    let id = UUID()
    var dependantId: String?
    var name = ""
    var relation: Relation?
    var share = ""
    var age = ""
    var guardian = ""

    var isMinor: Bool { Int(age).map { $0 < 18 } ?? false }

    /// Problems as keys of Text/*.json, each once. An empty list means the server will take it.
    static func problems(_ drafts: [NomineeDraft]) -> [String] {
        var found: [String] = []
        func add(_ key: String) { if !found.contains(key) { found.append(key) } }
        let shares = drafts.map { Rules.hundredths($0.share) }
        if shares.contains(where: { $0 == nil }) { add("e_share") }
        if drafts.isEmpty || shares.contains(where: { $0.map { $0 <= 0 || $0 > 10000 } ?? false }) || shares.compactMap({ $0 }).reduce(0, +) != 10000 {
            add("e_sum")
        }
        for d in drafts {
            if d.name.trimmingCharacters(in: .whitespaces).isEmpty { add("e_name") }
            if d.relation == nil { add("e_relation") }
            if d.isMinor && d.guardian.trimmingCharacters(in: .whitespaces).isEmpty { add("e_guardian") }
        }
        return found
    }

    /// The board's form expects the husband or wife when there is one. Only a reminder: the board decides.
    static func expectsSpouse(_ drafts: [NomineeDraft], family: [Dependant]) -> Bool {
        family.contains { $0.relation == Relation.spouse.rawValue } && drafts.first?.relation != nil && drafts.first?.relation != .spouse
    }

    var input: NomineeInput? {
        guard let h = Rules.hundredths(share), let relation else { return nil }
        let g = guardian.trimmingCharacters(in: .whitespaces)
        return NomineeInput(dependantId: dependantId, fullName: name.trimmingCharacters(in: .whitespaces), relation: relation.rawValue, age: Int(age),
                            sharePercent: Double(h) / 100, isMinor: isMinor, guardianName: g.isEmpty ? nil : g)
    }
}

enum Relation: String, CaseIterable, Identifiable {
    case spouse, son, daughter, mother, father, brother, sister, grandchild, other
    var id: String { rawValue }
    var line: String { "rel_" + rawValue }
    static func line(_ code: String) -> String { (Relation(rawValue: code) ?? .other).line }
}

/// What the NGO's own list says about the card. It often has no end date, so it never says that a card is good.
enum CardState {
    static func lines(_ record: WorkerRecord?, hasDate: Bool) -> [String] {
        guard let record else { return [] }
        switch record.cardStatus {
        case "approved":
            let got = ["yes": "got_yes", "no": "got_no"][record.cardReceived] // "unknown" is not a no
            return (hasDate ? [] : ["given"]) + (got.map { [$0] } ?? [])
        case "filled": return ["filled"]
        case "waiting": return ["checked"]
        case "renewal": return ["renewing"]
        case "lapsed": return ["renew_over"]
        case "not_approved", "rejected": return ["refused"]
        case "not_applied": return ["card_none"]
        default: return []
        }
    }
}

/// What the renewal page says. It never says that there is no need to renew when nobody wrote down when the card ends.
enum Renewal {
    struct Papers {
        var card: Enrollment?
        /// The state of a new form that is with us ("captured") or with the board ("submitted"): nobody is told to renew a second time. The Android app has the same rule (CardDates).
        var waiting: String?
    }

    static func line(card: Enrollment?, waiting: String? = nil, record: WorkerRecord?, today: String) -> (line: String, day: String?) {
        if let card, let until = card.validUntil {
            let isOver = until < today || card.status == "lapsed"
            if !isOver, (card.renewalDueOn ?? until) > today { return ("renew_none", nil) }
            if let waiting { return (form(waiting), nil) }
            return isOver ? ("renew_over", nil) : ("renew_by", until)
        }
        if let waiting { return (form(waiting), nil) }
        guard let record, record.cardStatus != "approved" else { return ("renew_unknown", nil) }
        return (CardState.lines(record, hasDate: false).first ?? "renew_unknown", nil)
    }

    private static func form(_ status: String) -> String { status == "submitted" ? "checked" : "filled" }
}

extension Camp {
    /// "Sample Site, Sample Mandal, Hyderabad", with whatever of it is known.
    var place: String { [site, mandal, district].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: ", ") }
}

/// What a scheme's state means for the worker, in the order the first screen shows them.
enum SchemeState: Int, CaseIterable {
    case renewalDue, claimInProgress, active, family, unlocksOn, claimed, notEligible, unknown

    init(_ chip: SchemeChip) {
        switch chip.stateChip {
        case "renewal_due": self = .renewalDue
        case "claim_in_progress": self = .claimInProgress
        // not a no: something is not written down, or the worker has stopped it. The website and the Android app sort by the same codes.
        case "not_eligible" where ["details_missing", "age_unknown", "card_date_missing", "paused"].contains(chip.reasonCode ?? ""): self = .unknown
        // the worker is covered, but it is not theirs to ask for: the server takes this claim only from the nominee of a worker who has died
        case "active": self = SchemeLook.isForFamily(chip.schemeCode) ? .family : .active
        case "unlocks_on": self = .unlocksOn
        case "claimed": self = .claimed
        case "not_eligible": self = .notEligible
        default: self = .unknown
        }
    }

    /// The worker can ask for it right now. A card that must be renewed soon is still a good card, so nobody waits with a claim until it is renewed.
    static func canAsk(_ chip: SchemeChip) -> Bool {
        chip.state == "active" && ["active", "renewal_due"].contains(chip.stateChip) && !SchemeLook.isForFamily(chip.schemeCode)
    }

    /// Things that need the worker first, then what can be asked for, then what opens next, then the rest. The server's order breaks ties.
    static func forHome(_ chips: [SchemeChip]) -> [SchemeChip] {
        chips.enumerated().sorted { a, b in
            let x = SchemeState(a.element), y = SchemeState(b.element)
            if x != y { return x.rawValue < y.rawValue }
            let p = date(a.element, x) ?? "9999", q = date(b.element, y) ?? "9999"
            return p == q ? a.offset < b.offset : p < q
        }.map(\.element)
    }

    static func date(_ c: SchemeChip, _ s: SchemeState) -> String? {
        switch s {
        case .unlocksOn: c.unlocksOn
        case .renewalDue: c.renewalDueOn ?? c.validUntil
        default: nil
        }
    }

    func text(_ chip: SchemeChip, _ words: Words) -> String {
        switch self {
        case .renewalDue: words("st_renewal")
        case .claimInProgress: words("st_claim")
        case .active: words("st_active")
        case .family: words("st_family")
        case .unlocksOn: chip.unlocksOn.map { words("st_unlocks", words.day($0)) } ?? words("st_no")
        case .claimed: words("st_claimed")
        case .notEligible: words("st_no")
        case .unknown: words("st_unknown")
        }
    }
}

/// One picture and one short name for each scheme the server knows, in every language. The server has names in three languages only.
enum SchemeLook {
    /// Money after the worker's death. The website and the Android app sort by the same codes.
    static func isForFamily(_ code: String) -> Bool { code.hasPrefix("DEATH_") || code.hasPrefix("FUNERAL_") }

    static func picture(_ code: String) -> String {
        switch code {
        case "DEATH_NATURAL": "death"
        case "DEATH_ACCIDENTAL": "accident"
        case "FUNERAL_EXPENSES": "funeral"
        case "EDU_SCHOLARSHIP": "training"
        case "MATERNITY": "birth"
        case "MARRIAGE_ASSISTANCE": "marriage"
        case "PENSION": "pension"
        case "HOSPITAL": "hospital"
        case "DISABILITY": "disability"
        case "DISABILITY_AIDS": "aids"
        case "SKILL_TRAINING": "training"
        default: "benefits"
        }
    }

    private static let names = [
        "DEATH_NATURAL": "b_death_nat", "DEATH_ACCIDENTAL": "b_death_acc", "FUNERAL_EXPENSES": "b_funeral", "EDU_SCHOLARSHIP": "b_school",
        "MATERNITY": "b_birth", "MARRIAGE_ASSISTANCE": "b_marriage", "PENSION": "b_pension",
        "HOSPITAL": "b_hospital", "DISABILITY": "b_disability", "DISABILITY_AIDS": "b_aids", "SKILL_TRAINING": "b_training",
    ]

    static func name(_ code: String, _ words: Words, server: String? = nil) -> String {
        names[code].map { words($0) } ?? server ?? words("m_benefits")
    }

    /// Who it is for or when, in the website's words: "you can ask" is only half of it for money that comes after an accident.
    static func condition(_ code: String, _ words: Words) -> String? {
        names[code].map { $0 + "_p" }.flatMap { words.has($0) ? words($0) : nil }
    }

    /// The reason in the worker's language when the server's code is known, otherwise the server's own sentence.
    static func reason(_ chip: SchemeChip, _ words: Words) -> String? {
        if isForFamily(chip.schemeCode), SchemeState(chip) == .family || chip.stateChip == "renewal_due" { return nil } // "you can ask for this" is not true of the family's money
        if let code = chip.reasonCode, words.has("r_" + code) { return words("r_" + code) }
        return chip.reason
    }
}

/// What a spoken question is about. Matching happens on the phone.
enum Question: CaseIterable {
    case school, claim, renew, nominee, talk, get

    private var signs: [String] {
        switch self {
        case .school: ["school", "scholar", "education", "study", "చదువు", "స్కూల్", "విద్య", "स्कूल", "पढ़ाई", "छात्रवृत्ति", "اسکول", "پڑھائی", "ସ୍କୁଲ", "ପାଠ", "ಸ್ಕೂಲ್", "ಶಾಲೆ", "ಓದು", "ஸ்கூல்", "படிப்பு", "பள்ளி"]
        case .claim: ["claim", "application", "paid", "క్లెయిమ్", "అప్లికేషన్", "दावा", "अर्जी", "क्लेम", "درخواست", "کلیم", "ଦରଖାସ୍ତ", "କ୍ଲେମ", "ಅರ್ಜಿ", "ಕ್ಲೈಮ್", "மனு", "க்ளைம்"]
        case .renew: ["renew", "expire", "రెన్యూ", "తేదీ", "रिन्यू", "नवीनीकरण", "तारीख", "رینیو", "تاریخ", "ତାରିଖ", "ରିନ୍ୟୁ", "ರಿನ್ಯೂ", "ತಾರೀಕು", "புதுப்பி", "தேதி"]
        case .nominee: ["nominee", "after me", "నామినీ", "नॉमिनी", "नामांकित", "نامنی", "ନୋମିନି", "ನಾಮಿನಿ", "நாமினி"]
        case .talk: ["call", "phone", "help", "talk", "complain", "ఫోన్", "సాయం", "సహాయం", "మాట్లాడ", "फोन", "फ़ोन", "मदद", "बात", "शिकायत", "فون", "مدد", "بات", "شکایت", "ଫୋନ", "ସାହାଯ୍ୟ", "ಫೋನ್", "ಸಹಾಯ", "ಮಾತಾಡ", "போன்", "உதவி", "பேச"]
        case .get: ["scheme", "benefit", "money", "get", "పథకం", "బెనిఫిట్", "పైసలు", "డబ్బు", "योजना", "फायदा", "फायदे", "पैसा", "मिल", "اسکیم", "فائد", "پیس", "مل", "ସୁବିଧା", "ଯୋଜନା", "ଟଙ୍କା", "ಸವಲತ್ತು", "ಯೋಜನೆ", "ದುಡ್ಡು", "சலுகை", "திட்டம்", "பணம்"]
        }
    }

    static func about(_ heard: String) -> Question? {
        let t = heard.lowercased()
        return t.isEmpty ? nil : allCases.first { q in q.signs.contains { t.contains($0) } }
    }
}
