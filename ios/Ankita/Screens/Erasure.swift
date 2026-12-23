import SwiftUI

extension Erasure {
    /// Staff have asked, and the worker has not said yes or no yet.
    var isWaitingForWorker: Bool { self.open && !youConfirmed }
    /// Where it stands, in one line of Text/*.json.
    var line: String { youConfirmed ? "x_wait" : "x_asked" }
}

/// Tells the worker, where they cannot miss it, that their record may be deleted for good.
struct ErasureRow: View {
    @EnvironmentObject var app: AppModel

    var body: some View {
        if let erasure = app.erasure {
            Row(picture: "stop", title: app.words(erasure.line), ground: erasure.isWaitingForWorker ? .brick : .mist) { app.open(.erasure) } detail: {}
                .accessibilityIdentifier("erasure-asked")
        }
    }
}

/// Deleting everything Ankita holds about the worker, for good. Nobody can do this for them: it is asked twice, keeping the record is always the
/// first and as big a button, and until staff have finished it the worker can still change their mind.
struct ErasureScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var work = Work()
    @State private var isAsking = false
    @State private var isKept = false

    private var now: Erasure { app.erasure ?? Erasure(open: false, youConfirmed: false) }

    var body: some View {
        let now = self.now
        ZStack {
            Screen(title: { $0("x_h") }, picture: "stop", back: app.back, read: { w in lines(now).map { w($0) } }) {
                if isKept { Notice(text: app.words("x_kept"), kind: .good) }
                if now.open { Notice(text: app.words(now.line)) }
                if !now.youConfirmed {
                    Row(picture: "list", title: app.words("x_p"))
                    Row(picture: "card", title: app.words("x_card"))
                    Row(picture: "field", title: app.words("x_who"))
                }
                if let p = work.problem { Notice(text: app.words(p), kind: .wrong) }
                if now.open || !isKept {
                    BigButton(title: app.words("x_no"), symbol: "checkmark", isBusy: work.isBusy) { if now.open { keep() } else { app.back() } }.accessibilityIdentifier("keep")
                }
                if !now.youConfirmed {
                    BigButton(title: app.words("x_b"), symbol: "trash.fill", kind: .warning) { app.speaker.stop(); isKept = false; work.problem = nil; isAsking = true }
                        .disabled(work.isBusy).accessibilityIdentifier("delete")
                }
            }
            if isAsking {
                Ask(picture: "stop", question: { $0("x_p") }, detail: { $0("x_card") }, yes: { $0("x_yes") }, no: { $0("x_no") }, isWarning: true, isBusy: work.isBusy, onYes: {
                    app.speaker.stop()
                    work.run {
                        defer { isAsking = false }
                        try await app.answerErasure(yes: true)
                    }
                }, onNo: {
                    app.speaker.stop()
                    isAsking = false
                    if now.open { keep() } else { isKept = true }
                })
            }
        }
        .task { await app.checkErasure() }
    }

    /// Also the answer to our staff: it ends their request.
    private func keep() {
        app.speaker.stop()
        work.run {
            try await app.answerErasure(yes: false)
            isKept = true
        }
    }

    private func lines(_ now: Erasure) -> [String] {
        (isKept ? ["x_kept"] : []) + (now.open ? [now.line] : []) + (now.youConfirmed ? ["x_no"] : ["x_p", "x_card", "x_who", "x_no", "x_b"])
    }
}
