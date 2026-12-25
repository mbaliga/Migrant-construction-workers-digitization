import SwiftUI

/// The worker's card and everything on it.
struct CardScreen: View {
    @EnvironmentObject var app: AppModel
    @State private var load = Load<(worker: Fetched<WorkerDetail>, card: Enrollment?, record: WorkerRecord?)>.waiting
    @State private var tries = 0
    @State private var isLeaving = false
    @StateObject private var work = Work()

    var body: some View {
        ZStack {
            Screen(title: { $0("tab_card") }, picture: "register", read: lines) {
                Loaded(load: load, retry: { load = .waiting; tries += 1 }) { found in
                    SavedNotice(isSaved: found.worker.isSaved)
                    if app.erasure?.open == true { ErasureRow() }
                    face(facts(found.worker.value, found.card, found.record, app.words))
                    if let record = found.record, !record.camps.isEmpty { camps(record.camps) }
                }
                Tiles {
                    Tile(picture: "nominee", title: app.words("nominee")) { app.open(.nominee) }.accessibilityIdentifier("nominee")
                    Tile(picture: "family", title: app.words("family")) { app.open(.family) }.accessibilityIdentifier("family")
                    Tile(picture: "renew", title: app.words("renew_h")) { app.open(.renewal) }.accessibilityIdentifier("renewal")
                    Tile(picture: "place", title: app.words("details")) { app.open(.details) }.accessibilityIdentifier("details")
                    Tile(picture: "agree", title: app.words("perms")) { app.open(.permissions) }.accessibilityIdentifier("permissions")
                    Tile(picture: "web", title: app.words("language")) { app.speaker.stop(); app.isChoosingLanguage = true }.accessibilityIdentifier("change-language")
                }
                BigButton(title: app.words("sign_out"), symbol: "rectangle.portrait.and.arrow.right", kind: .quiet) { app.speaker.stop(); isLeaving = true }.accessibilityIdentifier("sign-out")
            }
            if isLeaving {
                Ask(picture: "secret", question: { $0("sign_out_q") }, yes: { $0("sign_out") }, isWarning: true, isBusy: work.isBusy,
                    onYes: { work.run { await app.signOut() } }, onNo: { isLeaving = false })
            }
        }
        .task(id: tries) { await app.checkErasure() }
        .task(id: tries) {
            do {
                let worker = try await app.api.worker()
                // The record is newer than some servers, and the card is worth showing without it
                load = .ready((worker, try? await app.api.card().value, try? await app.api.record().value))
            } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    private func camps(_ all: [Camp]) -> some View {
        Card {
            HStack(spacing: 12) {
                Picture(name: "place", size: 48)
                Text(app.words("camps_h")).style(.sub)
            }
            ForEach(Array(all.enumerated()), id: \.offset) { _, camp in
                VStack(alignment: .leading, spacing: 0) {
                    Text(camp.place).style(.body, bold: true)
                    Text(camp.date.map { app.words.day($0) } ?? app.words("camp_date_no")).style(.small)
                }
                .accessibilityElement(children: .combine)
            }
        }
        .foregroundStyle(Color.ink)
        .accessibilityIdentifier("camps")
    }

    private func face(_ lines: [String]) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(alignment: .top, spacing: 14) {
                Image(systemName: "person.fill").resizable().scaledToFit().padding(.horizontal, 12).padding(.top, 14) // never a face: the plain profile icon
                    .foregroundStyle(Color.brick).frame(width: 78, height: 92, alignment: .bottom).background(Color.cream).clipShape(RoundedRectangle(cornerRadius: 6)).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 6) {
                    ForEach(Array(lines.enumerated()), id: \.offset) { i, line in
                        Text(line).style(i == 0 ? .sub : .small).foregroundStyle(.white)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(16)
            Rectangle().fill(Color.marigold).frame(height: 9)
        }
        .background(Color.peacock)
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("card")
    }

    private func facts(_ worker: WorkerDetail, _ card: Enrollment?, _ record: WorkerRecord?, _ w: Words) -> [String] {
        let number = card?.registrationNo ?? record?.registrationNo
        let until = card?.validUntil ?? record?.validUntil
        var all = [worker.fullName]
        if let number { all.append(w("reg_no", number)) } else if let receipt = record?.receiptNo { all.append(w("receipt_no") + " " + receipt) }
        if let until, until >= Day.today() { all.append(w("valid", w.day(until))) }
        all += CardState.lines(record, hasDate: until != nil).map { w($0) }
        if record == nil && number == nil { all.append(w("r_pending_approval")) }
        if let last = worker.aadhaarLast4 { all.append(w("aadhaar", last)) }
        return all
    }

    private func lines(_ w: Words) -> [String] {
        guard let found = load.value else { return [] }
        let asked = app.erasure.flatMap { $0.open ? [w($0.line)] : nil } ?? []
        return asked + facts(found.worker.value, found.card, found.record, w).filter { !$0.contains("XXXX") } // never say an Aadhaar number aloud, not even the end of it
    }
}

struct FamilyScreen: View {
    @EnvironmentObject var app: AppModel
    @State private var load = Load<Fetched<[Dependant]>>.waiting
    @State private var tries = 0

    var body: some View {
        Screen(title: { $0("family") }, picture: "family", back: app.back, read: { w in
            (load.value?.value ?? []).map { $0.fullName + ", " + w(Relation.line($0.relation)) } + [w("fam_note")]
        }) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { family in
                SavedNotice(isSaved: family.isSaved)
                if family.value.isEmpty { Notice(text: app.words("fam_none")) }
                ForEach(family.value) { p in
                    Card {
                        Text(p.fullName).style(.sub)
                        Text([app.words(Relation.line(p.relation)), (p.age ?? p.ageAtCapture).map(String.init), p.isStudent == true ? app.words("student") : nil].compactMap { $0 }.joined(separator: " · ")).style(.body)
                    }
                    .foregroundStyle(Color.ink)
                    .accessibilityElement(children: .combine)
                }
                Text(app.words("fam_note")).style(.body).foregroundStyle(Color.ink)
                BigButton(title: app.words("m_help"), symbol: "phone.fill", kind: .quiet) { app.go(.help) }
            }
        }
        .task(id: tries) {
            do { load = .ready(try await app.api.family()) } catch is CancellationError {} catch { load = .failed(error) }
        }
    }
}

struct NomineeScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var work = Work()
    @State private var load = Load<(people: Fetched<Nominees>, family: [Dependant])>.waiting
    @State private var tries = 0
    @State private var drafts: [NomineeDraft]?
    @State private var problems: [String] = []
    @State private var isSaved = false

    var body: some View {
        Screen(title: { $0("nominee") }, picture: "nominee", back: { if drafts != nil { drafts = nil } else { app.back() } }, read: { w in
            let people = load.value?.people.value.nominees ?? []
            return [w("nom_p")] + (people.isEmpty ? [w("nom_none")] : people.map { "\($0.fullName), \(w(Relation.line($0.relation))), \(Rules.shareText($0.sharePercent))%" })
        }) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { found in
                if drafts == nil { shown(found.people) } else { editing(found) }
            }
        }
        .task(id: tries) {
            do {
                let people = try await app.api.nominees()
                load = .ready((people, (try? await app.api.family().value) ?? []))
            } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    @ViewBuilder private func shown(_ found: Fetched<Nominees>) -> some View {
        SavedNotice(isSaved: found.isSaved)
        if isSaved { Notice(text: app.words("saved"), kind: .good) }
        if let p = work.problem { Notice(text: app.words(p), kind: .wrong) }
        Text(app.words("nom_p")).style(.body).foregroundStyle(Color.ink)
        if found.value.nominees.isEmpty { Notice(text: app.words("nom_none")) }
        ForEach(found.value.nominees) { n in
            Card {
                Text(n.fullName).style(.sub)
                Text("\(app.words(Relation.line(n.relation))) · \(Rules.shareText(n.sharePercent))%").style(.body)
                if let g = n.guardianName { Text(g).style(.body) }
            }
            .foregroundStyle(Color.ink)
        }
        BigButton(title: app.words("change"), symbol: "pencil") {
            app.speaker.stop()
            isSaved = false
            problems = []
            work.problem = nil
            let now = found.value.nominees.map { NomineeDraft(dependantId: $0.dependantId, name: $0.fullName, relation: Relation(rawValue: $0.relation), share: Rules.shareText($0.sharePercent), age: $0.age.map(String.init) ?? "", guardian: $0.guardianName ?? "") }
            drafts = now.isEmpty ? [NomineeDraft(share: "100")] : now
        }
        .disabled(found.isSaved) // without signal there is nobody to save it with
        .accessibilityIdentifier("change")
    }

    @ViewBuilder private func editing(_ found: (people: Fetched<Nominees>, family: [Dependant])) -> some View {
        let rows = Binding(get: { drafts ?? [] }, set: { drafts = $0 })
        ForEach(rows) { $row in
            Card {
                Field(title: app.words("name"), text: $row.name, content: .name, id: "name")
                Text(app.words("relation")).style(.body, bold: true).foregroundStyle(Color.ink)
                Menu {
                    ForEach(Relation.allCases) { r in Button(app.words(r.line)) { row.relation = r } }
                } label: {
                    HStack {
                        Text(row.relation.map { app.words($0.line) } ?? "–").style(.sub, bold: false)
                        Spacer()
                        Image(systemName: "chevron.up.chevron.down").font(.system(size: 18, weight: .bold))
                    }
                    .foregroundStyle(Color.ink)
                    .padding(.horizontal, 16).frame(minHeight: 60)
                    .background(Color.white, in: RoundedRectangle(cornerRadius: 8))
                    .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.peacock, lineWidth: 2))
                }
                .accessibilityIdentifier("relation")
                HStack(alignment: .bottom, spacing: 12) {
                    Field(title: app.words("age"), text: digits($row.age, 3), keyboard: .numberPad, id: "age")
                    Field(title: app.words("share"), text: $row.share, keyboard: .decimalPad, id: "share")
                }
                if row.isMinor { Field(title: app.words("guardian"), text: $row.guardian, content: .name, id: "guardian") }
                if rows.wrappedValue.count > 1 { BigButton(title: app.words("remove"), symbol: "trash", kind: .quiet) { drafts?.removeAll { $0.id == row.id } } }
            }
        }
        let total = rows.wrappedValue.compactMap { Rules.hundredths($0.share) }.reduce(0, +)
        Notice(text: app.words("total", Rules.shareText(total)), kind: total == 10000 ? .good : .know)
        BigButton(title: app.words("add_person"), symbol: "plus", kind: .quiet) { drafts?.append(NomineeDraft()) }.accessibilityIdentifier("add")
        ForEach(problems, id: \.self) { Notice(text: app.words($0), kind: .wrong) }
        if let p = work.problem { Notice(text: app.words(p), kind: .wrong) }
        if NomineeDraft.expectsSpouse(rows.wrappedValue, family: found.family) { Notice(text: app.words("w_spouse")) }
        BigButton(title: app.words("save"), symbol: "checkmark", isBusy: work.isBusy) {
            problems = NomineeDraft.problems(rows.wrappedValue)
            guard problems.isEmpty else { return }
            let people = rows.wrappedValue.compactMap(\.input)
            work.run {
                do { try await app.api.replaceNominees(people, version: found.people.value.version) } catch let error as APIError where error.isConflict {
                    drafts = nil
                    tries += 1
                    throw error
                }
                isSaved = true
                drafts = nil
                tries += 1
            }
        }
        .accessibilityIdentifier("save")
        BigButton(title: app.words("no_back"), symbol: "arrow.uturn.backward", kind: .quiet) { drafts = nil }
    }

    private func digits(_ b: Binding<String>, _ max: Int) -> Binding<String> { Binding(get: { b.wrappedValue }, set: { b.wrappedValue = Rules.onlyDigits($0, max: max) }) }
}

/// The few things a worker may change alone. The office changes the rest.
struct DetailsScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var work = Work()
    @State private var load = Load<Fetched<WorkerDetail>>.waiting
    @State private var tries = 0
    @State private var address = ""
    @State private var account = ""
    @State private var accountAgain = ""
    @State private var bank = ""
    @State private var ifsc = ""
    @State private var isSaved = false

    var body: some View {
        Screen(title: { $0("details") }, picture: "place", back: app.back, read: { [$0("details_note"), $0("address"), $0("account"), $0("bank"), $0("ifsc")] }) {
            Loaded(load: load, retry: { load = .waiting; tries += 1 }) { worker in
                SavedNotice(isSaved: worker.isSaved)
                Field(title: app.words("address"), text: $address, isWide: true, id: "address")
                Field(title: app.words("account"), text: Binding(get: { account }, set: { account = Rules.onlyDigits($0, max: 20) }), keyboard: .numberPad, id: "account")
                if let end = Rules.lastDigits(worker.value.bankAccount) { Text(app.words("account_now", end)).style(.body).foregroundStyle(Color.ink) }
                if !account.isEmpty {
                    Field(title: app.words("account_again"), text: Binding(get: { accountAgain }, set: { accountAgain = Rules.onlyDigits($0, max: 20) }), keyboard: .numberPad, id: "account-again")
                }
                Field(title: app.words("bank"), text: $bank, id: "bank")
                Field(title: app.words("ifsc"), text: Binding(get: { ifsc }, set: { ifsc = String($0.uppercased().prefix(11)) }), keyboard: .asciiCapable, id: "ifsc")
                if let p = work.problem { Notice(text: app.words(p), kind: .wrong) }
                if isSaved { Notice(text: app.words("saved"), kind: .good) }
                BigButton(title: app.words("save"), symbol: "checkmark", isBusy: work.isBusy) { save(worker.value) }.disabled(worker.isSaved).accessibilityIdentifier("save")
                Text(app.words("details_note")).style(.body).foregroundStyle(Color.ink)
            }
        }
        .task(id: tries) {
            do {
                let w = try await app.api.worker()
                (address, account, accountAgain, bank, ifsc) = (w.value.presentAddress ?? "", "", "", w.value.bankName ?? "", w.value.ifsc ?? "")
                load = .ready(w)
            } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    private func save(_ w: WorkerDetail) {
        isSaved = false
        if !ifsc.isEmpty && Rules.ifsc(ifsc) == nil { return work.problem = "e_ifsc" }
        if !Rules.isAccountTyped(account, again: accountAgain) { return work.problem = "e_account" }
        func changed(_ new: String, _ old: String?) -> String? { new == old ?? "" ? nil : new }
        let fields = WorkerChange(presentAddress: changed(address, w.presentAddress),
                                  bankAccount: account.isEmpty ? nil : account,
                                  bankName: changed(bank, w.bankName), ifsc: changed(ifsc, w.ifsc), preferredLanguage: changed(app.language.rawValue, w.preferredLanguage))
        work.run {
            do { try await app.api.change(fields, version: w.version) } catch let error as APIError where error.isConflict {
                tries += 1 // what somebody else wrote is what they look at next
                throw error
            }
            isSaved = true
            tries += 1
        }
    }
}

/// What the worker says yes to, shown and read out before the yes: the same notice that is played before a form, and its version goes with the yes.
struct AgreeScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var work = Work()
    let purpose: String
    let back: () -> Void
    let onYes: (String) async throws -> Void

    var body: some View {
        let text = ConsentNotice.shared.text(app.language)
        Screen(title: { $0(purpose) }, picture: "agree", back: back, read: { ConsentNotice.shared.text($0.language).spoken }) {
            Text(text.title).style(.sub).foregroundStyle(Color.ink)
            ForEach(Array(text.again.enumerated()), id: \.offset) { _, part in
                VStack(alignment: .leading, spacing: 6) {
                    if let heading = part.heading { Text(heading).style(.sub) }
                    ForEach(part.lines, id: \.self) { Text($0).style(.body) }
                }
                .foregroundStyle(Color.ink)
            }
            Text(text.ask).style(.sub).foregroundStyle(Color.ink)
            if let p = work.problem { Notice(text: app.words(p), kind: .wrong) }
            BigButton(title: text.yes, symbol: "checkmark", isBusy: work.isBusy) { work.run { try await onYes(ConsentNotice.shared.version) } }.accessibilityIdentifier("agree-yes")
            BigButton(title: text.no, kind: .quiet, action: back).accessibilityIdentifier("agree-no")
        }
        .background(Color.white)
    }
}

struct PermissionsScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var work = Work()
    @State private var load = Load<[Consent]>.waiting
    @State private var tries = 0
    @State private var stopping: Consent?
    @State private var asking: String?
    private let purposes = [("enrollment", "board"), ("benefit_tracking", "benefits"), ("research", "list")]

    var body: some View {
        ZStack {
            if let asking {
                AgreeScreen(purpose: "p_" + asking, back: { app.speaker.stop(); self.asking = nil }) { notice in
                    try await app.api.sayYes(asking, notice: notice)
                    app.speaker.stop()
                    self.asking = nil
                    tries += 1
                }
            } else {
                Screen(title: { $0("perms") }, picture: "agree", back: app.back, read: { w in purposes.map { w("p_" + $0.0) + ". " + state($0.0, w) } + [w("pv3")] }) {
                    Loaded(load: load, retry: { load = .waiting; tries += 1 }) { _ in
                        if let p = work.problem { Notice(text: app.words(p), kind: .wrong) }
                        ForEach(purposes, id: \.0) { purpose, picture in
                            let given = consent(purpose)
                            Card {
                                HStack(alignment: .top, spacing: 12) {
                                    Picture(name: picture, size: 56)
                                    VStack(alignment: .leading, spacing: 6) {
                                        Text(app.words("p_" + purpose)).style(.sub)
                                        HStack(alignment: .firstTextBaseline, spacing: 7) {
                                            Image(systemName: given == nil ? "circle" : "checkmark.circle.fill").font(.system(size: 17, weight: .bold)).foregroundStyle(given == nil ? Color.soft : .peacock)
                                            Text(state(purpose, app.words)).style(.body)
                                        }
                                    }
                                }
                                .foregroundStyle(Color.ink)
                                if purpose == "enrollment" {
                                    Text(app.words(given != nil ? "p_needed" : "p_ask")).style(.small).foregroundStyle(Color.soft)
                                } else if let given {
                                    BigButton(title: app.words("p_stop"), kind: .quiet) { app.speaker.stop(); stopping = given }.accessibilityIdentifier("stop-\(purpose)")
                                } else {
                                    BigButton(title: app.words("p_allow"), symbol: "checkmark") { app.speaker.stop(); asking = purpose }.accessibilityIdentifier("allow-\(purpose)")
                                }
                            }
                        }
                        Text(app.words("pv3")).style(.body).foregroundStyle(Color.ink)
                        if app.erasure != nil { BigButton(title: app.words("x_h"), symbol: "trash", kind: .quiet) { app.open(.erasure) }.accessibilityIdentifier("erasure") }
                        BigButton(title: app.words("m_help"), symbol: "phone.fill", kind: .quiet) { app.go(.help) }
                    }
                }
            }
            if let stopping {
                Ask(picture: "stop", question: { $0(stopping.purpose == "benefit_tracking" ? "p_stop_track_q" : "p_stop_research_q") }, yes: { $0("p_stop") }, isWarning: true, isBusy: work.isBusy, onYes: {
                    work.run {
                        defer { self.stopping = nil }
                        try await app.api.stop(stopping)
                        tries += 1
                    }
                }, onNo: { app.speaker.stop(); self.stopping = nil })
            }
        }
        .task(id: tries) { await app.checkErasure() }
        .task(id: tries) {
            do { load = .ready(try await app.api.consents()) } catch is CancellationError {} catch { load = .failed(error) }
        }
    }

    private func consent(_ purpose: String) -> Consent? { load.value?.first { $0.purpose == purpose && $0.withdrawnAt == nil } }
    private func state(_ purpose: String, _ w: Words) -> String { consent(purpose).map { w("p_given", w.day($0.givenAt)) } ?? w("p_off") }
}
