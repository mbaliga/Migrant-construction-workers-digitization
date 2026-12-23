import AVFoundation
import SwiftUI

/// Where a build points. The values come from Config/Base.xcconfig through Info.plist.
struct Build {
    /// Nil in a trial app without a server: it runs on the sample people inside the phone.
    let server: URL?
    let isTrial: Bool

    static let current: Build = {
        let info = Bundle.main.infoDictionary ?? [:]
        let host = info["AnkitaServer"] as? String ?? ""
        return Build(server: host.isEmpty ? nil : URL(string: "https://" + host), isTrial: info["AnkitaTrial"] as? String == "YES")
    }()
}

enum Page: Hashable {
    case scheme(String), claim(Claim), startClaim(String?), renewal, nominee, family, details, permissions, erasure, ask
}

enum Tab: CaseIterable, Hashable {
    case benefits, claims, card, help

    var picture: String {
        switch self {
        case .benefits: "benefits"
        case .claims: "form"
        case .card: "register"
        case .help: "help"
        }
    }

    var line: String {
        switch self {
        case .benefits: "m_benefits"
        case .claims: "tab_claims"
        case .card: "tab_card"
        case .help: "m_help"
        }
    }
}

@MainActor
final class AppModel: ObservableObject {
    @Published private(set) var words: Words
    @Published private(set) var hasLanguage: Bool
    @Published var isChoosingLanguage = false
    /// The voice that reads the screens, and the words it can read. Nil until it is found, and where this phone has none.
    @Published private(set) var voice: (AVSpeechSynthesisVoice, Language)?
    @Published private(set) var isSignedIn: Bool
    /// Set when the server ended the sign-in, so the first screen can say why the worker is back there.
    @Published var wasSignedOut = false
    /// Whether somebody has asked to delete this worker's record for good. Nil until it is known, and where the server has no such thing.
    @Published private(set) var erasure: Erasure?
    @Published var tab = Tab.benefits { didSet { if tab != oldValue { path = [] } } }
    @Published var path: [Page] = []

    let api: AnkitaAPI
    let speaker = Speaker()
    let isSample: Bool
    let isTrial: Bool
    private let store: SessionStore
    private static let languageKey = "language"

    var language: Language { words.language }

    init(build: Build = .current, transport: Transport? = nil, store: SessionStore? = nil) {
        let store = store ?? KeychainStore()
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("-fresh") { // the screen tests start from an empty phone
            UserDefaults.standard.removeObject(forKey: Self.languageKey)
            store.session = nil
            store.workerId = nil
            UIView.setAnimationsEnabled(false) // the Macs that run the tests draw slowly
        }
        #endif
        self.store = store
        isSample = build.server == nil
        isTrial = build.isTrial
        // The sample people live only as long as the app is open, so a sign-in from last time has nobody to belong to.
        if isSample { store.session = nil; store.workerId = nil }
        api = AnkitaAPI(base: build.server ?? SampleServer.base, transport: transport ?? (build.server == nil ? SampleServer() : NetworkTransport()), store: store, cache: AnswerCache())
        let chosen = UserDefaults.standard.string(forKey: Self.languageKey).flatMap(Language.init(rawValue:))
        hasLanguage = chosen != nil
        words = Words(chosen ?? Self.phoneLanguage)
        isSignedIn = store.session != nil && store.workerId != nil
        let language = words.language
        Task {
            await api.use(language)
            await api.whenSignedOut { [weak self] in Task { @MainActor in self?.leave(because: true) } }
        }
    }

    /// Also when the app comes back to the front, because a better voice may have been downloaded in Settings.
    func findVoice() {
        let language = language
        Task.detached {
            let found = Speaker.voice(for: language)
            await MainActor.run { if self.language == language { self.voice = found } }
        }
    }

    /// Before anyone has chosen, the first screen's own words follow the phone.
    private static var phoneLanguage: Language {
        for id in Locale.preferredLanguages {
            if let l = Language(rawValue: String(id.prefix { $0 != "-" && $0 != "_" })) { return l }
        }
        return .en
    }

    func choose(_ language: Language) {
        speaker.stop()
        UserDefaults.standard.set(language.rawValue, forKey: Self.languageKey)
        words = Words(language)
        hasLanguage = true
        isChoosingLanguage = false
        voice = nil
        findVoice()
        Task { await api.use(language) }
    }

    func signedIn() {
        speaker.stop()
        wasSignedOut = false
        path = []
        tab = .benefits
        isSignedIn = true
    }

    /// Asked whenever a screen that shows it opens. Without signal, what was known stays.
    func checkErasure() async {
        guard isSignedIn, let found = try? await api.erasure(), isSignedIn else { return }
        erasure = found
    }

    func answerErasure(yes: Bool) async throws { erasure = try await api.answerErasure(yes: yes) }

    func signOut() async {
        await api.signOut()
        leave(because: false)
    }

    private func leave(because ended: Bool) {
        guard isSignedIn else { return }
        speaker.stop()
        path = []
        tab = .benefits
        wasSignedOut = ended
        erasure = nil
        isSignedIn = false
    }

    func open(_ page: Page) { speaker.stop(); path.append(page) }
    func back() { speaker.stop(); if !path.isEmpty { path.removeLast() } }
    func go(_ t: Tab) { speaker.stop(); path = []; tab = t }
}

/// Phone numbers. The NGO's own are empty until it gives them: the app then says "soon" instead of showing a number that nobody answers.
/// The board's office numbers come first: they are on its contact page, the free one only in its FAQ, and nobody has rung any of them yet.
/// The board's numbers and the helplines are the ones on ankita.support, taken from the board's site and the National Commission for Women's list.
enum Contacts {
    static let phone: String? = nil
    static let whatsapp: String? = nil
    static let complaintOfficer: (name: String, phone: String)? = nil
    static let boardFree = ("1800 3070 8787", "180030708787")
    static let boardOffice = [("040 2344 7738", "04023447738"), ("040 2344 7739", "04023447739")]
}
