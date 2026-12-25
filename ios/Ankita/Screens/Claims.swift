import SwiftUI

struct ClaimsScreen: View {
    @EnvironmentObject var app: AppModel
    @State private var load = Load<Fetched<[Claim]>>.waiting
    @State private var tries = 0

    var body: some View {
        Screen(title: { $0("tab_claims") }, picture: "form", read: { w in
            guard let claims = load.value?.value else { return [] }
            return claims.isEmpty ? [w("claims_none")] : claims.map { SchemeLook.name($0.schemeCode, w) + ". " + w(ClaimState.line($0.status)) }
        }) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { claims in
                SavedNotice(isSaved: claims.isSaved)
                if claims.value.isEmpty { Notice(text: app.words("claims_none")) }
                ForEach(claims.value) { claim in
                    Row(picture: SchemeLook.picture(claim.schemeCode), title: SchemeLook.name(claim.schemeCode, app.words)) { app.open(.claim(claim)) } detail: {
                        Text(app.words(ClaimState.line(claim.status))).style(.body).foregroundStyle(claim.status == "rejected" ? Color.brick : .ink)
                        Climb(status: claim.status).frame(maxWidth: 190)
                    }
                }
            }
            BigButton(title: app.words("claim_start"), symbol: "plus") { app.open(.startClaim(nil)) }.accessibilityIdentifier("start-claim")
        }
        .task(id: "\(tries)\(app.path.count)") {
            guard app.path.isEmpty else { return } // read again on coming back, when a new claim may be there
            do { load = .ready(try await app.api.claims()) } catch is CancellationError {} catch { load = .failed(error) }
        }
    }
}

enum ClaimState {
    static func line(_ status: String) -> String {
        ["draft", "filed", "under_review", "paid", "rejected"].contains(status) ? "c_" + status : "st_unknown"
    }
}

struct ClaimScreen: View {
    @EnvironmentObject var app: AppModel
    let claim: Claim

    var body: some View {
        Screen(title: { SchemeLook.name(claim.schemeCode, $0) }, picture: SchemeLook.picture(claim.schemeCode), back: app.back, read: lines) {
            Climb(status: claim.status)
            ForEach(Array(lines(app.words).enumerated()), id: \.offset) { i, line in
                Text(line).style(i == 0 ? .heading : .body).foregroundStyle(i == 0 && claim.status == "rejected" ? Color.brick : .ink)
            }
            Row(picture: "field", title: app.words("c_q_p"))
            BigButton(title: app.words("m_help"), symbol: "phone.fill", kind: .quiet) { app.go(.help) }
        }
    }

    private func lines(_ w: Words) -> [String] {
        [w(ClaimState.line(claim.status)), claim.status == "rejected" ? claim.statusReason.map { w("c_why") + " " + $0 } : nil, claim.filedOn.map { w("c_on", w.day($0)) }, claim.boardRefNo.map { w("c_ref", $0) }].compactMap { $0 }
    }
}

struct StartClaimScreen: View {
    @EnvironmentObject var app: AppModel
    let code: String?
    @StateObject private var work = Work()
    @State private var load = Load<[SchemeChip]>.waiting
    @State private var picked: SchemeChip?
    @State private var tries = 0

    var body: some View {
        ZStack {
            Screen(title: { $0("c_which") }, picture: "form", back: app.back, read: { w in
                let open = load.value ?? []
                return open.isEmpty ? [w("c_nothing")] : open.map { SchemeLook.name($0.schemeCode, w, server: $0.name) }
            }) {
                Loaded(load: load, retry: { load = .waiting; tries += 1 }) { open in
                    if let problem = work.problem { Notice(text: app.words(problem), kind: .wrong) }
                    if open.isEmpty { Notice(text: app.words("c_nothing")) }
                    Tiles {
                        ForEach(open) { chip in
                            Tile(picture: SchemeLook.picture(chip.schemeCode), title: SchemeLook.name(chip.schemeCode, app.words, server: chip.name)) { app.speaker.stop(); picked = chip }
                                .accessibilityIdentifier("pick-\(chip.schemeCode)")
                        }
                    }
                }
            }
            if let picked {
                Ask(picture: SchemeLook.picture(picked.schemeCode),
                    question: { w in [SchemeLook.name(picked.schemeCode, w, server: picked.name), SchemeLook.condition(picked.schemeCode, w), w("c_q")].compactMap { $0 }.joined(separator: "\n") },
                    detail: { $0("c_q_p") }, yes: { $0("claim_start") }, isBusy: work.isBusy, onYes: start) {
                        app.speaker.stop()
                        if code == nil { self.picked = nil } else { app.back() }
                    }
            }
        }
        .task(id: tries) {
            do {
                let open = try await app.api.schemes().value.filter(SchemeState.canAsk)
                load = .ready(open)
                if let code { picked = open.first { $0.schemeCode == code } }
            } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    private func start() {
        guard let picked else { return }
        app.speaker.stop()
        work.run {
            do {
                let claim = try await app.api.startClaim(picked.schemeCode)
                app.go(.claims)
                app.open(.claim(claim))
            } catch {
                self.picked = nil
                throw error
            }
        }
    }
}
