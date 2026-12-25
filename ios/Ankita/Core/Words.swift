import Foundation

/// The eight languages, in the order the website lists them.
enum Language: String, CaseIterable, Identifiable, Codable {
    case te, hi, ur, or, bho, kn, ta, en

    var id: String { rawValue }

    /// The language's name in its own letters, so nobody needs to read English to find it.
    var name: String {
        switch self {
        case .te: "తెలుగు"
        case .hi: "हिन्दी"
        case .ur: "اردو"
        case .or: "ଓଡ଼ିଆ"
        case .bho: "भोजपुरी"
        case .kn: "ಕನ್ನಡ"
        case .ta: "தமிழ்"
        case .en: "English"
        }
    }

    /// Ankita, written in the letters of the language.
    var brand: String {
        switch self {
        case .te: "అంకిత"
        case .hi, .bho: "अंकिता"
        case .ur: "انکیتا"
        case .or: "ଅଙ୍କିତା"
        case .kn: "ಅಂಕಿತಾ"
        case .ta: "அங்கிதா"
        case .en: "Ankita"
        }
    }

    var isRightToLeft: Bool { self == .ur }

    /// Only English has been read by a person. The others are machine drafts, and the app says so until a native speaker has checked them.
    var isReviewed: Bool { self == .en }

    /// Voices that can read this language aloud, best first. Bhojpuri is close enough for the Hindi voice; Urdu falls back to the
    /// Hindi voice reading the Hindi words, the way the website does it.
    var spokenAs: [(voice: String, words: Language)] {
        switch self {
        case .bho: [("bho", .bho), ("hi", .bho)]
        case .ur: [("ur", .ur), ("hi", .hi)]
        case .en: [("en-IN", .en), ("en", .en)]
        default: [(rawValue, self)]
        }
    }

    /// Dates in the language's own month names, always with the digits 0 to 9, because that is how cards and receipts are printed.
    var dateLocale: Locale {
        let base = self == .bho ? "hi_IN" : "\(rawValue)_IN"
        return Locale(identifier: base + "@numbers=latn")
    }

    /// What the server is told. It has scheme names in Telugu, Hindi and English only, so the others name a second choice.
    var acceptLanguage: String {
        switch self {
        case .en: "en"
        case .te: "te, en;q=0.5"
        case .hi: "hi, en;q=0.5"
        case .bho, .ur: "\(rawValue), hi;q=0.8, en;q=0.5"
        default: "\(rawValue), en;q=0.5"
        }
    }
}

/// Every line the app says, in one language. The lines live in Text/<language>.json, with the same keys in every file.
struct Words {
    let language: Language
    private let lines: [String: String]

    init(_ language: Language) {
        self.language = language
        lines = Words.load(language)
    }

    /// `words("valid", "14 Mar 2027")` puts the date where the line has {0}.
    func callAsFunction(_ key: String, _ values: String...) -> String {
        guard var line = lines[key] else {
            assertionFailure("no line called \(key) in \(language)")
            return ""
        }
        for (i, value) in values.enumerated() { line = line.replacingOccurrences(of: "{\(i)}", with: value) }
        return line
    }

    func has(_ key: String) -> Bool { lines[key] != nil }

    static func load(_ language: Language) -> [String: String] {
        guard let url = Bundle.main.url(forResource: language.rawValue, withExtension: "json"),
              let data = try? Data(contentsOf: url),
              let lines = try? JSONDecoder().decode([String: String].self, from: data)
        else { fatalError("Text/\(language.rawValue).json is missing or broken") }
        return lines
    }

    func day(_ iso: String?) -> String {
        guard let iso, let date = Day.parse(iso) else { return iso ?? "" }
        let f = DateFormatter()
        f.locale = language.dateLocale
        f.timeZone = Day.india
        f.dateFormat = "d MMM yyyy"
        return f.string(from: date)
    }
}

/// Calendar days as the server sends them: `2027-03-14`, always India's day.
enum Day {
    static let india = TimeZone(identifier: "Asia/Kolkata")!
    static var calendar: Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = india
        return c
    }

    private static func formatter() -> DateFormatter {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = india
        f.dateFormat = "yyyy-MM-dd"
        return f
    }

    /// Takes a plain day, or a moment such as `2026-12-09T20:10:00Z`, which can already be the next day in India.
    static func parse(_ text: String) -> Date? {
        if text.count > 10 {
            let iso = ISO8601DateFormatter()
            if let d = iso.date(from: text) { return d }
            iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            if let d = iso.date(from: text) { return d }
        }
        return formatter().date(from: String(text.prefix(10)))
    }

    static func text(_ date: Date) -> String { formatter().string(from: date) }

    static func today(plus days: Int = 0, now: Date = Date()) -> String {
        text(calendar.date(byAdding: .day, value: days, to: now)!)
    }
}

/// The notice of apps/tools/consent_notice.py: Text/consent_notice.json, the same words as in the Android apps.
struct ConsentNotice: Decodable {
    struct Part: Decodable { var heading: String?; var lines: [String] }
    struct Text: Decodable { var code, title, ask, yes, no: String
        var again: [Part]

        /// All of it in the order it is read out, and then the two answers.
        var everything: [String] { spoken + [yes, no] }
        var spoken: [String] { [title] + again.flatMap { part in (part.heading.map { [$0] } ?? []) + part.lines } + [ask] }
    }

    var version: String
    var languages: [Text]

    static let shared: ConsentNotice = {
        guard let url = Bundle.main.url(forResource: "consent_notice", withExtension: "json"), let data = try? Data(contentsOf: url),
              let notice = try? JSONDecoder().decode(ConsentNotice.self, from: data)
        else { fatalError("Text/consent_notice.json is missing or broken") }
        return notice
    }()

    func text(_ language: Language) -> Text { languages.first { $0.code == language.rawValue } ?? languages[0] }
}
