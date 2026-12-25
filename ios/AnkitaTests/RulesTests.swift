import XCTest
@testable import Ankita

/// The same cases the server's own rules are tested with (shared-model/src/test), so phone and server never disagree.
final class RulesTests: XCTestCase {
    func testPhone() {
        for good in ["9876543210", "09876543210", "919876543210", "+91 98765 43210", "0091-98765-43210", "(98765) 43210", "९८७६५४३२१०", "౯౮౭౬౫౪౩౨౧౦"] {
            XCTAssertEqual(Rules.phone(good), "+919876543210", good)
        }
        for bad in ["", "98765", "5876543210", "98765432101", "+1 9876543210", "98765abc10", "+9876543210"] { XCTAssertNil(Rules.phone(bad), bad) }
        for whole in ["9876543210", "919876543210", "09187654321", "+91 91876 54321", "౯౮౭౬౫౪౩౨౧౦"] { XCTAssertTrue(Rules.isWholePhone(whole), whole) }
        for part in ["987654321", "9198765432", ""] { XCTAssertFalse(Rules.isWholePhone(part), part) }
    }

    func testPin() {
        for good in ["2581", "1235", "9870"] { XCTAssertTrue(Rules.pinIsGood(good), good) }
        for bad in ["1111", "1234", "4321", "0123", "9876", "2580", "1947", "123", "12345", "12a4", ""] { XCTAssertFalse(Rules.pinIsGood(bad), bad) }
        XCTAssertEqual(Rules.weakPins.count, 28)
    }

    func testIfsc() {
        XCTAssertEqual(Rules.ifsc(" sbin 0001234 "), "SBIN0001234")
        for bad in ["SBIN1001234", "SBI0001234", "SBIN00012345", ""] { XCTAssertNil(Rules.ifsc(bad), bad) }
    }

    func testShares() {
        XCTAssertEqual(Rules.hundredths("33.33"), 3333)
        XCTAssertEqual(Rules.hundredths("12.5%"), 1250)
        XCTAssertEqual(Rules.hundredths("50"), 5000)
        for bad in ["33.333", "-5", "abc", "", "1000", "5."] { XCTAssertNil(Rules.hundredths(bad), bad) }
        XCTAssertEqual(Rules.shareText(33.33), "33.33")
        XCTAssertEqual(Rules.shareText(12.5), "12.5")
        XCTAssertEqual(Rules.shareText(100.0), "100")
        XCTAssertEqual(Rules.shareText(33.05), "33.05")
    }

    func testNomineesMustAddUpToExactlyAHundred() {
        func d(_ name: String, _ r: Relation?, _ share: String, _ age: String = "30", _ guardian: String = "") -> NomineeDraft { NomineeDraft(name: name, relation: r, share: share, age: age, guardian: guardian) }
        XCTAssertEqual(NomineeDraft.problems([d("A", .spouse, "33.33"), d("B", .son, "33.33"), d("C", .daughter, "33.34")]), [])
        XCTAssertEqual(NomineeDraft.problems([d("A", .spouse, "33.33"), d("B", .son, "33.33"), d("C", .daughter, "33.33")]), ["e_sum"])
        XCTAssertEqual(NomineeDraft.problems([d("A", .spouse, "0"), d("B", .son, "100")]), ["e_sum"])
        XCTAssertEqual(NomineeDraft.problems([d("", nil, "100")]), ["e_name", "e_relation"])
        XCTAssertEqual(NomineeDraft.problems([d("A", .son, "100", "12")]), ["e_guardian"])
        XCTAssertEqual(NomineeDraft.problems([d("A", .son, "100", "12", "Grandmother")]), [])
        XCTAssertEqual(NomineeDraft.problems([d("A", .son, "half")]), ["e_share", "e_sum"])
        XCTAssertEqual(NomineeDraft.problems([]), ["e_sum"])
        let family = [Dependant(id: "1", fullName: "W", relation: "spouse")]
        XCTAssertTrue(NomineeDraft.expectsSpouse([d("A", .son, "100")], family: family))
        XCTAssertFalse(NomineeDraft.expectsSpouse([d("A", .spouse, "100")], family: family))
        XCTAssertFalse(NomineeDraft.expectsSpouse([d("A", .son, "100")], family: []))
    }

    func testHomeOrder() {
        func s(_ code: String, _ chip: String, opens: String? = nil) -> SchemeChip { SchemeChip(schemeCode: code, name: code, stateChip: chip, unlocksOn: opens) }
        let sorted = SchemeState.forHome([s("a", "not_eligible"), s("b", "unlocks_on", opens: "2027-05-01"), s("c", "active"), s("d", "unlocks_on", opens: "2027-02-01"), s("e", "renewal_due"), s("f", "something_new"), s("g", "active")])
        XCTAssertEqual(sorted.map(\.schemeCode), ["e", "c", "g", "d", "b", "a", "f"])
    }

    func testMoneyAfterDeathIsForTheFamily() {
        func s(_ code: String, _ chip: String) -> SchemeChip { SchemeChip(schemeCode: code, name: code, stateChip: chip, reasonCode: "active") }
        XCTAssertEqual(["DEATH_NATURAL", "DEATH_ACCIDENTAL", "FUNERAL_EXPENSES", "PENSION"].map { SchemeState(s($0, "active")) }, [.family, .family, .family, .active])
        XCTAssertEqual(SchemeState(s("DEATH_NATURAL", "renewal_due")), .renewalDue)
        for (code, state) in [("details_missing", SchemeState.unknown), ("age_unknown", .unknown), ("paused", .unknown), ("no_dependant", .notEligible)] {
            var chip = s("MATERNITY", "not_eligible"); chip.reasonCode = code
            XCTAssertEqual(SchemeState(chip), state, code)
        }
        XCTAssertNil(SchemeLook.reason(s("DEATH_NATURAL", "active"), Words(.en)))
        XCTAssertEqual(SchemeState.forHome([s("DEATH_NATURAL", "active"), s("PENSION", "active")]).map(\.schemeCode), ["PENSION", "DEATH_NATURAL"])
    }

    func testAClaimCanBeStartedInTheMonthACardMustBeRenewed() {
        func can(_ code: String, _ chip: String, _ state: String? = "active") -> Bool { SchemeState.canAsk(SchemeChip(schemeCode: code, name: code, stateChip: chip, state: state)) }
        XCTAssertTrue(can("PENSION", "active") && can("EDU_SCHOLARSHIP", "renewal_due"))
        XCTAssertFalse(can("DEATH_NATURAL", "renewal_due") || can("PENSION", "claim_in_progress") || can("PENSION", "claimed") || can("PENSION", "not_eligible", "not_eligible") || can("PENSION", "active", nil))
    }

    func testANewAccountIsTypedWholeAndTwice() {
        XCTAssertTrue(Rules.isAccountTyped("", again: "") && Rules.isAccountTyped("00112233445", again: "00112233445"))
        for (a, b) in [("00112233445", ""), ("00112233445", "00112233446"), ("12345", "12345"), ("******1234", "******1234")] { XCTAssertFalse(Rules.isAccountTyped(a, again: b), a) }
        XCTAssertEqual(Rules.lastDigits("******1234"), "1234")
        XCTAssertNil(Rules.lastDigits(nil))
    }

    func testAmountOnlyWhenTheNGOHasCheckedIt() {
        var c = SchemeChip(schemeCode: "PENSION", name: "", amountInr: 5000, amountIsPlaceholder: true, needsVerification: true, stateChip: "active")
        XCTAssertNil(c.checkedAmount)
        c.amountIsPlaceholder = false
        XCTAssertNil(c.checkedAmount)
        c.needsVerification = false
        XCTAssertEqual(c.checkedAmount, 5000)
        c.needsVerification = nil // the server said nothing: do not show money
        XCTAssertNil(c.checkedAmount)
    }

    func testCardNeverSaysMoreThanTheListKnows() {
        func lines(_ status: String, _ got: String, _ hasDate: Bool = false) -> [String] {
            CardState.lines(WorkerRecord(name: "A", cardStatus: status, cardReceived: got, camps: []), hasDate: hasDate)
        }
        XCTAssertEqual(lines("approved", "yes"), ["given", "got_yes"])
        XCTAssertEqual(lines("approved", "no", true), ["got_no"])
        XCTAssertEqual(lines("approved", "unknown"), ["given"], "nobody wrote it down: that is not a no")
        XCTAssertEqual(lines("filled", "no"), ["filled"], "nobody has sent it to the board yet")
        XCTAssertEqual(lines("waiting", "no"), ["checked"])
        XCTAssertEqual(lines("something_new", "yes"), [])
        XCTAssertEqual(CardState.lines(nil, hasDate: false), [])
    }

    func testNobodyHearsThatACardNeedNotBeRenewedWhenItsDateIsNotKnown() {
        func says(_ status: String?, _ card: Enrollment? = nil, _ waiting: String? = nil) -> String {
            Renewal.line(card: card, waiting: waiting, record: status.map { WorkerRecord(name: "A", cardStatus: $0, cardReceived: "unknown", camps: []) }, today: "2026-12-25").line
        }
        func card(_ status: String, _ until: String?, _ due: String? = nil) -> Enrollment { Enrollment(id: "1", validUntil: until, renewalDueOn: due, status: status) }
        XCTAssertEqual(says("approved"), "renew_unknown")
        XCTAssertEqual(says(nil), "renew_unknown")
        XCTAssertEqual(says("not_applied"), "card_none")
        XCTAssertEqual(says("waiting", card("submitted", nil)), "checked")
        XCTAssertEqual(says("approved", card("approved", "2027-12-24", "2027-11-24")), "renew_none")
        XCTAssertEqual(says("approved", card("approved", "2027-01-04", "2026-12-04")), "renew_by")
        XCTAssertEqual(says("lapsed", card("lapsed", "2026-12-01")), "renew_over")
        XCTAssertEqual(says("waiting", card("lapsed", "2026-12-01"), "submitted"), "checked", "the new form is with the board already")
        XCTAssertEqual(says("filled", card("approved", "2026-12-01"), "captured"), "filled")
        XCTAssertEqual(says("approved", card("approved", "2027-01-04", "2026-12-04"), "submitted"), "checked", "nobody is told to renew a second time")
        XCTAssertEqual(says(nil, card("lapsed", "2026-12-01"), "submitted"), "checked")
    }

    func testSpokenQuestions() {
        XCTAssertEqual(Question.about("when does my scholarship start"), .school)
        XCTAssertEqual(Question.about("मेरी अर्जी का क्या हुआ"), .claim)
        XCTAssertEqual(Question.about("కార్డ్ రెన్యూవల్ ఎలా"), .renew)
        XCTAssertEqual(Question.about("என் நாமினி யார்"), .nominee)
        XCTAssertEqual(Question.about("ನನಗೆ ಯಾರ ಜೊತೆಯಾದರೂ ಮಾತಾಡಬೇಕು"), .talk)
        XCTAssertNil(Question.about(""))
        XCTAssertNil(Question.about("xyz"))
    }
}

@MainActor
final class WordsTests: XCTestCase {
    func testEveryLanguageHasEveryLine() throws {
        let english = Words.load(.en)
        let slot = try NSRegularExpression(pattern: #"\{\d\}"#)
        func slots(_ s: String) -> [String] { slot.matches(in: s, range: NSRange(s.startIndex..., in: s)).map { String(s[Range($0.range, in: s)!]) }.sorted() }
        for l in Language.allCases {
            let lines = Words.load(l)
            XCTAssertEqual(Set(lines.keys), Set(english.keys), "\(l)")
            for (key, line) in lines {
                XCTAssertFalse(line.isEmpty, "\(l) \(key)")
                XCTAssertEqual(slots(line), slots(english[key]!), "\(l) \(key)")
            }
        }
    }

    func testTheNoticeIsThereInEveryLanguage() {
        let english = ConsentNotice.shared.text(.en)
        for l in Language.allCases {
            let text = ConsentNotice.shared.text(l)
            XCTAssertEqual(text.code, l.rawValue)
            XCTAssertEqual(text.again.map(\.lines.count), english.again.map(\.lines.count), "\(l)")
            XCTAssertFalse(text.everything.contains(""), "\(l)")
        }
        XCTAssertTrue(english.everything.contains { $0.contains("Aadhaar") })
    }

    /// A letter with no shape in the brand's fonts would show as a system font in the middle of a word.
    func testFontsCoverEveryLetter() {
        for l in Language.allCases {
            let font = Lettering.font(.body, l)
            XCTAssertTrue(font.fontName.hasPrefix(l == .ur ? "AnkitaNastaliq" : "Anek"), "\(l): \(font.fontName)")
            func shapes(_ f: UIFont) -> CharacterSet { CTFontCopyCharacterSet(f as CTFont) as CharacterSet }
            let own = shapes(font).intersection(shapes(Lettering.font(.title, l))).union(shapes(Lettering.font(.body, .en)))
            let letters = Set((Array(Words.load(l).values) + [l.name, l.brand] + ConsentNotice.shared.text(l).everything).joined().unicodeScalars)
            let missing = letters.filter { $0.value > 0x20 && ![0x200c, 0x200d].contains($0.value) && !own.contains($0) }
            XCTAssertTrue(missing.isEmpty, "\(l) has no shape for \(missing)")
        }
    }

    func testDatesUseTheDigitsPrintedOnCards() {
        for l in Language.allCases {
            let text = Words(l).day("2027-03-14")
            XCTAssertTrue(text.contains("14") && text.contains("2027"), "\(l): \(text)")
        }
        XCTAssertEqual(Words(.en).day("2027-03-14"), "14 Mar 2027")
        XCTAssertEqual(Words(.en).day("2026-12-09T20:10:00Z"), "10 Dec 2026", "already the next day in India")
        XCTAssertEqual(Words(.en).day(nil), "")
    }

    /// Not a check, a record: which languages this iPhone can read aloud, and in which it can turn speech into words by itself.
    func testPrintVoices() {
        for l in Language.allCases {
            let v = Speaker.voice(for: l)
            print("VOICE \(l): \(v.map { "\($0.0.language) \($0.0.name), words in \($0.1)" } ?? "none")   HEARS: \(Ear.recogniser(for: l)?.locale.identifier ?? "none")")
        }
    }

    func testEveryPictureIsThere() {
        for name in ["marriage", "birth", "training", "pension", "death", "accident", "funeral", "woman", "cheat", "nominee", "family", "renew", "place", "agree", "web", "benefits", "form", "help"] {
            XCTAssertNotNil(UIImage(named: "tile-" + name), name)
        }
        for name in ["sms", "code", "secret", "card", "benefits", "form", "register", "help", "renew", "calendar", "nominee", "family", "agree", "list", "place", "board", "pay", "complaint", "stop", "field"] {
            XCTAssertNotNil(UIImage(named: "p-" + name), name)
        }
    }
}
