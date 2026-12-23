import SwiftUI

/// Every screen: the trial notice, a bar with the way back and the Listen button, then the page. `read` gives the lines that Listen reads, in
/// whichever words the voice can speak.
struct Screen<Content: View>: View {
    @EnvironmentObject var app: AppModel
    var title: (Words) -> String
    var picture: String?
    var ground = Color.mist
    var back: (() -> Void)?
    var read: (Words) -> [String]
    @ViewBuilder let content: Content

    var body: some View {
        VStack(spacing: 0) {
            TrialStrip()
            Bar(back: back) { w in [title(w)] + read(w) }
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    HStack(spacing: 16) {
                        if let picture { Picture(name: picture, size: 88) }
                        Text(title(app.words)).style(.title).foregroundStyle(Color.ink).accessibilityAddTraits(.isHeader)
                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 20).padding(.vertical, 18)
                    .background(ground)
                    VStack(alignment: .leading, spacing: 18) { content }
                        .padding(20)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            .scrollDismissesKeyboard(.interactively)
        }
        .background(Color.white)
    }
}

struct TrialStrip: View {
    @EnvironmentObject var app: AppModel

    var body: some View {
        if app.isTrial {
            Text(app.words("beta")).style(.small).foregroundStyle(.white).multilineTextAlignment(.leading)
                .padding(.horizontal, 20).padding(.vertical, 6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.deep.ignoresSafeArea(edges: .top))
        } else {
            Color.deep.frame(height: 0).background(Color.deep.ignoresSafeArea(edges: .top))
        }
    }
}

struct Bar: View {
    @EnvironmentObject var app: AppModel
    var back: (() -> Void)?
    let read: (Words) -> [String]

    var body: some View {
        HStack(spacing: 12) {
            if let back {
                Button(action: back) {
                    Image(systemName: "chevron.backward").font(.system(size: 24, weight: .bold)).foregroundStyle(Color.peacock)
                        .frame(width: 56, height: 52)
                        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.peacock, lineWidth: 2))
                }
                .buttonStyle(Press())
                .accessibilityLabel(app.words("back"))
                .accessibilityIdentifier("back")
            } else {
                HStack(spacing: 8) {
                    Image("mark").resizable().frame(width: 38, height: 38)
                    Text(app.language.brand).style(.heading).foregroundStyle(Color.peacock).lineLimit(1).minimumScaleFactor(0.7)
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(app.language.brand)
            }
            Spacer(minLength: 0)
            ListenButton(read: read)
        }
        .padding(.horizontal, 20).padding(.vertical, 10)
        .background(Color.white)
    }
}

/// Reads the screen aloud. It shows only when this phone has a voice for the language.
struct ListenButton: View {
    @EnvironmentObject var app: AppModel
    let read: (Words) -> [String]
    @State private var id = UUID()

    var body: some View {
        if let (voice, spoken) = app.voice {
            Inner(speaker: app.speaker, id: id, title: app.words("listen"), stop: app.words("stop")) {
                app.speaker.toggle(id, read(spoken == app.language ? app.words : Words(spoken)), voice: voice)
            }
        }
    }

    private struct Inner: View {
        @ObservedObject var speaker: Speaker
        let id: UUID
        let title: String
        let stop: String
        let action: () -> Void

        var body: some View {
            let on = speaker.reading == id
            Button(action: action) {
                HStack(spacing: 9) {
                    Image(systemName: on ? "stop.fill" : "speaker.wave.2.fill").font(.system(size: 21, weight: .bold))
                    Text(on ? stop : title).style(.button).lineLimit(1).minimumScaleFactor(0.7)
                }
                .foregroundStyle(.white)
                .padding(.horizontal, 16)
                .frame(minHeight: 52)
                .background(Color.brick, in: RoundedRectangle(cornerRadius: 10))
            }
            .buttonStyle(Press())
            .accessibilityIdentifier("listen")
        }
    }
}

struct TabStrip: View {
    @EnvironmentObject var app: AppModel

    var body: some View {
        HStack(alignment: .top, spacing: 0) {
            ForEach(Tab.allCases, id: \.self) { tab in
                let on = app.tab == tab
                Button { app.go(tab) } label: {
                    VStack(spacing: 3) {
                        Rectangle().fill(on ? Color.marigold : .clear).frame(height: 6)
                        Picture(name: tab.picture, size: 38).opacity(on ? 1 : 0.8)
                        Text(app.words(tab.line)).font(Font(lettering(tab, on))).multilineTextAlignment(.center)
                            .foregroundStyle(on ? Color.ink : .soft)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .padding(.horizontal, 2).padding(.bottom, 4)
                    .frame(maxWidth: .infinity)
                    .contentShape(Rectangle())
                }
                .buttonStyle(Press())
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(app.words(tab.line))
                .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
                .accessibilityIdentifier("tab-\(tab)")
            }
        }
        .background(Color.white.ignoresSafeArea(edges: .bottom))
        .overlay(alignment: .top) { Rectangle().fill(Color.line).frame(height: 1) }
    }

    private func lettering(_ tab: Tab, _ on: Bool) -> UIFont {
        Lettering.fitting(app.words(tab.line), UIScreen.main.bounds.width / 4 - 8, Lettering.font(.small, app.language, bold: on))
    }
}

/// Loads something, and shows waiting, the answer, or what went wrong with a way to try again.
enum Load<T> {
    case waiting, ready(T), failed(Error)
    var value: T? { if case .ready(let v) = self { v } else { nil } }
}

struct Loaded<T, Content: View>: View {
    @EnvironmentObject var app: AppModel
    let load: Load<T>
    let retry: () -> Void
    @ViewBuilder let content: (T) -> Content

    var body: some View {
        switch load {
        case .waiting:
            ProgressView().controlSize(.large).tint(.peacock).frame(maxWidth: .infinity, minHeight: 180).accessibilityIdentifier("waiting")
        case .ready(let value):
            content(value)
        case .failed(let error):
            Notice(text: app.words(APIError.line(error)), kind: .wrong)
            BigButton(title: app.words("retry"), symbol: "arrow.clockwise", kind: .quiet, action: retry)
        }
    }
}

struct SavedNotice: View {
    @EnvironmentObject var app: AppModel
    let isSaved: Bool
    var body: some View { if isSaved { Notice(text: app.words("offline")) } }
}

/// "We are still checking these words": shown wherever money or a right is described, until a native speaker has read the language.
struct CheckingNotice: View {
    @EnvironmentObject var app: AppModel
    var body: some View { if !app.language.isReviewed { Notice(text: app.words("checking")) } }
}

/// One question over the whole screen, for steps that are hard to take back.
struct Ask: View {
    @EnvironmentObject var app: AppModel
    let picture: String
    let question: (Words) -> String
    var detail: ((Words) -> String)?
    let yes: (Words) -> String
    /// Its own words for no: then keeping things as they are comes first and is as big and as strong as the yes.
    var no: ((Words) -> String)?
    var isWarning = false
    var isBusy = false
    let onYes: () -> Void
    let onNo: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            TrialStrip()
            VStack(spacing: 22) {
                ViewThatFits(in: .vertical) { // with large text on a small phone the words scroll and the buttons stay
                    matter
                    ScrollView { matter }
                }
                .padding(.top, 60) // room for the Listen button
                .frame(maxHeight: .infinity)
                if let no {
                    BigButton(title: no(app.words), symbol: "checkmark", action: onNo).disabled(isBusy).accessibilityIdentifier("no")
                    BigButton(title: yes(app.words), symbol: "trash.fill", kind: .warning, isBusy: isBusy, action: onYes).accessibilityIdentifier("yes")
                } else {
                    BigButton(title: yes(app.words), kind: isWarning ? .warning : .main, isBusy: isBusy, action: onYes).accessibilityIdentifier("yes")
                    BigButton(title: app.words("no_back"), symbol: "arrow.uturn.backward", kind: .quiet, action: onNo).accessibilityIdentifier("no")
                }
            }
            .foregroundStyle(Color.ink)
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .overlay(alignment: .topTrailing) {
                ListenButton { w in [question(w), detail?(w) ?? ""] + (no.map { [$0(w), yes(w)] } ?? [yes(w), w("no_back")]) }.padding(20)
            }
        }
        .background(Color.white.ignoresSafeArea())
        .environment(\.layoutDirection, app.language.isRightToLeft ? .rightToLeft : .leftToRight)
    }

    private var matter: some View {
        VStack(spacing: 22) {
            Picture(name: picture, size: 130)
            Text(question(app.words)).style(.heading).multilineTextAlignment(.center)
            if let detail { Text(detail(app.words)).style(.body).multilineTextAlignment(.center) }
        }
        .frame(maxWidth: .infinity)
    }
}
