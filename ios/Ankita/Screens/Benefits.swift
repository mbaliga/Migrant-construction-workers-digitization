import SwiftUI

/// What the worker can get. The card that must be renewed comes first, because everything else depends on it.
struct HomeScreen: View {
    @EnvironmentObject var app: AppModel
    @State private var load = Load<Fetched<[SchemeChip]>>.waiting
    @State private var tries = 0

    private var chips: [SchemeChip] { SchemeState.forHome(load.value?.value ?? []) }
    private var mustRenew: Bool { chips.contains { SchemeState($0) == .renewalDue } }

    var body: some View {
        Screen(title: { $0("ben_h") }, picture: "benefits", ground: .marigold, read: read) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { schemes in
                SavedNotice(isSaved: schemes.isSaved)
                if app.erasure?.isWaitingForWorker == true { ErasureRow() }
                if mustRenew {
                    Row(picture: "renew", title: app.words("renew_h"), ground: .brick) { app.open(.renewal) } detail: {
                        if let day = chips.first?.validUntil { Text(app.words("renew_by", app.words.day(day))).style(.body).foregroundStyle(.white) }
                    }
                }
                if chips.isEmpty { Notice(text: app.words("home_none")) }
                ForEach(chips) { chip in
                    let state = SchemeState(chip)
                    Row(picture: SchemeLook.picture(chip.schemeCode), title: SchemeLook.name(chip.schemeCode, app.words, server: chip.name)) { app.open(.scheme(chip.schemeCode)) } detail: {
                        StateTag(state: state, text: state.text(chip, app.words))
                        if state == .active, let when = SchemeLook.condition(chip.schemeCode, app.words) { Text(when).style(.body).foregroundStyle(Color.ink) }
                    }
                    .accessibilityIdentifier("scheme-\(chip.schemeCode)")
                }
                CheckingNotice()
            }
            BigButton(title: app.words("ask"), symbol: "questionmark.bubble.fill") { app.open(.ask) }.accessibilityIdentifier("ask")
        }
        .task(id: tries) { await app.checkErasure() }
        .task(id: "\(tries)\(app.language)") {
            do { load = .ready(try await app.api.schemes()) } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    private func read(_ w: Words) -> [String] {
        guard load.value != nil else { return [] }
        let asked = app.erasure?.isWaitingForWorker == true ? [w("x_asked")] : []
        if chips.isEmpty { return asked + [w("home_none")] }
        return asked + chips.map { said($0, w) }
    }

    private func said(_ chip: SchemeChip, _ w: Words) -> String {
        let state = SchemeState(chip), when = state == .active ? SchemeLook.condition(chip.schemeCode, w) : nil
        return [SchemeLook.name(chip.schemeCode, w, server: chip.name), state.text(chip, w), when].compactMap { $0 }.joined(separator: ". ")
    }
}

/// A picture, a name and one thing about it. The whole row is the button.
struct Row<Detail: View>: View {
    let picture: String
    let title: String
    var ground = Color.mist
    var action: (() -> Void)?
    @ViewBuilder let detail: Detail

    init(picture: String, title: String, ground: Color = .mist, action: (() -> Void)? = nil, @ViewBuilder detail: () -> Detail) {
        self.picture = picture
        self.title = title
        self.ground = ground
        self.action = action
        self.detail = detail()
    }

    var body: some View {
        if let action {
            Button(action: action) { face }.buttonStyle(Press()).accessibilityElement(children: .combine).accessibilityAddTraits(.isButton)
        } else {
            face.accessibilityElement(children: .combine)
        }
    }

    private var face: some View {
        HStack(spacing: 14) {
            Picture(name: picture, size: ground == .mist ? 72 : 54)
                .padding(ground == .mist ? 0 : 9)
                .background { if ground != .mist { Circle().fill(.white) } }
            VStack(alignment: .leading, spacing: 7) {
                Text(title).style(.sub).foregroundStyle(ground == .brick ? Color.white : .ink)
                detail
            }
            .multilineTextAlignment(.leading)
            Spacer(minLength: 0)
            if action != nil {
                Image(systemName: "chevron.forward").font(.system(size: 20, weight: .bold)).foregroundStyle(ground == .brick ? Color.white : .peacock)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(ground, in: RoundedRectangle(cornerRadius: 10))
        .contentShape(Rectangle())
    }
}

extension Row where Detail == EmptyView {
    init(picture: String, title: String) { self.init(picture: picture, title: title, action: nil, detail: { EmptyView() }) }
}

struct SchemeScreen: View {
    @EnvironmentObject var app: AppModel
    let code: String
    @State private var load = Load<SchemeChip?>.waiting
    @State private var tries = 0

    var body: some View {
        let chip = load.value ?? nil
        Screen(title: { SchemeLook.name(code, $0, server: chip?.name) }, picture: SchemeLook.picture(code), back: app.back, read: { w in chip.map { lines($0, w) } ?? [] }) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { found in
                if let found {
                    let state = SchemeState(found)
                    StateTag(state: state, text: state.text(found, app.words)).scaleEffect(1.12, anchor: .leading)
                    if let when = SchemeLook.condition(code, app.words) { Text(when).style(.sub) }
                    if let why = SchemeLook.reason(found, app.words) { Text(why).style(.sub, bold: false) }
                    if let pay = money(found, app.words) { Row(picture: "pay", title: pay) }
                    ForEach(found.nomineeDisplay ?? [], id: \.self) { n in
                        Row(picture: "nominee", title: app.words("paid_to", n.name, Rules.shareText(n.sharePercent)))
                    }
                    if SchemeState.canAsk(found) { BigButton(title: app.words("claim_start"), symbol: "square.and.pencil") { app.open(.startClaim(code)) }.accessibilityIdentifier("start-claim") }
                    if state == .family { BigButton(title: app.words("nominee"), symbol: "person.fill") { app.open(.nominee) }.accessibilityIdentifier("nominee") }
                    if state == .renewalDue { BigButton(title: app.words("renew_how_btn"), symbol: "calendar") { app.open(.renewal) } }
                    if state == .claimInProgress { BigButton(title: app.words("tab_claims"), symbol: "list.bullet") { app.go(.claims) } }
                    if found.reasonCode == "no_nominee" { BigButton(title: app.words("nominee"), symbol: "person.fill") { app.open(.nominee) } }
                    CheckingNotice()
                } else {
                    Notice(text: app.words("e_missing"), kind: .wrong)
                }
            }
        }
        .task(id: "\(tries)\(app.path.count)") {
            do { load = .ready(try await app.api.schemes().value.first { $0.schemeCode == code }) } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    /// Nothing for a thing or a course, which is not money.
    private func money(_ c: SchemeChip, _ w: Words) -> String? { c.benefitType == "in-kind" ? nil : c.checkedAmount.map { w("upto", $0.formatted(.number.locale(Locale(identifier: "en_IN")))) } ?? w("amount") }

    private func lines(_ c: SchemeChip, _ w: Words) -> [String] {
        [SchemeState(c).text(c, w), SchemeLook.condition(c.schemeCode, w) ?? "", SchemeLook.reason(c, w) ?? "", money(c, w) ?? ""] + (c.nomineeDisplay ?? []).map { w("paid_to", $0.name, Rules.shareText($0.sharePercent)) }
    }
}

struct RenewalScreen: View {
    @EnvironmentObject var app: AppModel
    @State private var load = Load<Fetched<Renewal.Papers>>.waiting
    @State private var record: WorkerRecord?
    @State private var tries = 0

    var body: some View {
        Screen(title: { $0("renew_h") }, picture: "renew", back: app.back, read: { w in [status(w), w("renew_how")] }) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { papers in
                SavedNotice(isSaved: papers.isSaved)
                Row(picture: "calendar", title: status(app.words), detail: {
                    if let day = papers.value.card?.validUntil, day >= Day.today() { Text(app.words("valid", app.words.day(day))).style(.body).foregroundStyle(Color.ink) }
                })
                Row(picture: "field", title: app.words("renew_how"))
                BigButton(title: app.words("m_help"), symbol: "phone.fill") { app.go(.help) }
            }
        }
        .task(id: tries) {
            do {
                let papers = try await app.api.renewal()
                record = try? await app.api.record().value
                load = .ready(papers)
            } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    private func status(_ w: Words) -> String {
        guard let found = load.value else { return "" }
        let said = Renewal.line(card: found.value.card, waiting: found.value.waiting, record: record, today: Day.today())
        return said.day.map { w(said.line, w.day($0)) } ?? w(said.line)
    }
}

/// Questions as pictures, and a microphone where the phone itself can turn speech into words.
struct AskScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var ear = Ear()
    @State private var heard: String?
    @State private var problem: String?
    @State private var canListen = false

    private static let all: [(Question, String, String)] = [
        (.get, "benefits", "need_benefits"), (.claim, "form", "q_claim"), (.renew, "renew", "q_renew"),
        (.nominee, "nominee", "q_nominee"), (.talk, "help", "need_help"),
    ]

    var body: some View {
        Screen(title: { $0("ask") }, picture: "complaint", ground: .marigold, back: app.back, read: { w in [w(canListen ? "ask_p" : "ask_p2")] + Self.all.map { w($0.2) } }) {
            Text(app.words(canListen ? "ask_p" : "ask_p2")).style(.sub, bold: false).foregroundStyle(Color.ink)
            if canListen {
                BigButton(title: app.words(ear.isListening ? "listening" : "speak"), symbol: "mic.fill", isBusy: ear.isListening, action: listen)
                if let heard { Text(app.words("heard", heard)).style(.body) }
                if let problem { Notice(text: app.words(problem), kind: .wrong) }
            }
            Tiles {
                ForEach(Self.all, id: \.2) { q, picture, line in
                    Tile(picture: picture, title: app.words(line)) { answer(q) }.accessibilityIdentifier("q-\(line)")
                }
            }
            if canListen { Text(app.words("wk_mic")).style(.small).foregroundStyle(Color.soft) }
        }
        .onAppear { canListen = Ear.recogniser(for: app.language) != nil }
    }

    private func listen() {
        app.speaker.stop()
        problem = nil
        heard = nil
        Task {
            switch await ear.listen(app.language) {
            case .heard(let text):
                heard = text
                if let q = Question.about(text) {
                    try? await Task.sleep(for: .seconds(0.8)) // long enough to see what was understood
                    answer(q)
                } else { problem = "ask_sorry" }
            case .nothing: problem = "ask_sorry"
            case .notAllowed: problem = "mic_off"
            }
        }
    }

    private func answer(_ q: Question) {
        switch q {
        case .get, .school: app.go(.benefits)
        case .claim: app.go(.claims)
        case .talk: app.go(.help)
        case .renew: app.open(.renewal)
        case .nominee: app.open(.nominee)
        }
    }
}
