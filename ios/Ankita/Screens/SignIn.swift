import SwiftUI

/// The first screen: every language in its own letters, over the building site from the website.
struct LanguageScreen: View {
    @EnvironmentObject var app: AppModel
    private let columns = [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)]

    var body: some View {
        VStack(spacing: 0) {
            TrialStrip()
            ScrollView {
                VStack(spacing: 14) {
                    HStack(spacing: 10) {
                        Image("mark-deep").resizable().frame(width: 46, height: 46)
                        Text("Ankita").style(.title, in: .en).foregroundStyle(Color.deep)
                    }
                    .accessibilityElement(children: .combine)
                    .padding(.top, 14)
                    LazyVGrid(columns: columns, spacing: 12) {
                        ForEach(Language.allCases) { l in
                            Button { app.choose(l) } label: {
                                Text(l.name).style(.heading, in: l).foregroundStyle(Color.ink)
                                    .frame(maxWidth: .infinity, minHeight: 76)
                                    .background(Color.white)
                                    .overlay(alignment: .bottom) { Rectangle().fill(Color.peacock).frame(height: 6) }
                                    .clipShape(RoundedRectangle(cornerRadius: 10))
                            }
                            .buttonStyle(Press())
                            .environment(\.layoutDirection, .leftToRight)
                            .accessibilityIdentifier("language-\(l.rawValue)")
                        }
                    }
                }
                .padding(.horizontal, 20).padding(.bottom, 12)
            }
            .scrollBounceBehavior(.basedOnSize)
            Image("scene").resizable().scaledToFit().accessibilityHidden(true)
                .environment(\.layoutDirection, .leftToRight)
            Text(app.words("notgov")).style(.small).foregroundStyle(.white).multilineTextAlignment(.center)
                .padding(.horizontal, 20).padding(.top, 8).padding(.bottom, 4)
                .frame(maxWidth: .infinity)
                .background(Color.deep.ignoresSafeArea(edges: .bottom))
        }
        .background(Color.marigold.ignoresSafeArea())
    }
}

struct SignInFlow: View {
    @EnvironmentObject var app: AppModel
    enum Step: Hashable { case code(phone: String), setPin, usePin, newPin }
    @State private var steps: [Step] = []

    var body: some View {
        NavigationStack(path: $steps) {
            PhoneScreen(steps: $steps)
                .toolbar(.hidden, for: .navigationBar)
                .navigationDestination(for: Step.self) { step in
                    Group {
                        switch step {
                        case .code(let phone): CodeScreen(phone: phone, steps: $steps)
                        case .setPin: SetPinScreen()
                        case .usePin: UsePinScreen(steps: $steps)
                        case .newPin: NewPinScreen(steps: $steps)
                        }
                    }
                    .toolbar(.hidden, for: .navigationBar)
                }
        }
        .onChange(of: steps) { _ in app.speaker.stop() }
    }
}

/// Runs one button's work: shows it is busy, and turns an error into a line of words.
@MainActor
final class Work: ObservableObject {
    @Published var isBusy = false
    @Published var problem: String?

    func run(_ action: @escaping () async throws -> Void) {
        guard !isBusy else { return }
        isBusy = true
        problem = nil
        Task {
            do { try await action() } catch is CancellationError {} catch { problem = APIError.line(error) }
            isBusy = false
        }
    }
}

private struct WrongLine: View {
    @EnvironmentObject var app: AppModel
    let key: String?
    var body: some View { if let key { Notice(text: app.words(key), kind: .wrong) } }
}

/// Only in a trial app without a server: fills in the made-up person, so a tester never types a real number.
private struct SampleButton: View {
    @EnvironmentObject var app: AppModel
    let line: String
    let action: () -> Void

    var body: some View {
        if app.isSample {
            Button(action: action) {
                Text(app.words(line)).style(.small, bold: true).underline().foregroundStyle(Color.peacock).frame(minHeight: 48).multilineTextAlignment(.leading)
            }
            .accessibilityIdentifier("sample")
        }
    }
}

struct PhoneScreen: View {
    @EnvironmentObject var app: AppModel
    @Binding var steps: [SignInFlow.Step]
    @StateObject private var work = Work()
    @State private var phone = ""

    var body: some View {
        Screen(title: { $0("phone_h") }, picture: "sms", ground: .marigold, read: { [$0("phone_p"), $0("send_code"), $0("use_pin")] }) {
            if app.wasSignedOut { Notice(text: app.words("e_session")) }
            Field(title: app.words("phone_h"), text: $phone, keyboard: .phonePad, content: .telephoneNumber, id: "phone")
            Text(app.words("phone_p")).style(.body).foregroundStyle(Color.ink)
            WrongLine(key: work.problem)
            BigButton(title: app.words("send_code"), symbol: "message.fill", isBusy: work.isBusy, action: send).accessibilityIdentifier("send")
            SampleButton(line: "sample_btn") { phone = SampleServer.phone }
            BigButton(title: app.words("use_pin"), symbol: "lock.fill", kind: .quiet) { steps.append(.usePin) }.accessibilityIdentifier("use-pin")
            BigButton(title: app.words("language"), symbol: "globe", kind: .quiet) { app.speaker.stop(); app.isChoosingLanguage = true }.accessibilityIdentifier("change-language")
        }
    }

    private func send() {
        guard let number = Rules.phone(phone) else { return work.problem = "bad_phone" }
        work.run {
            try await app.api.requestCode(phone: number)
            steps.append(.code(phone: number))
        }
    }
}

struct CodeScreen: View {
    @EnvironmentObject var app: AppModel
    let phone: String
    @Binding var steps: [SignInFlow.Step]
    @StateObject private var work = Work()
    @State private var code = ""

    var body: some View {
        Screen(title: { $0("otp_h") }, picture: "code", ground: .marigold, back: { steps.removeLast() }, read: { [$0("otp_p"), $0("cheat1")] }) {
            Text(app.words("otp_p")).style(.body).foregroundStyle(Color.ink)
            Digits(text: $code, count: 6, label: app.words("otp_h"), content: .oneTimeCode, id: "code")
            WrongLine(key: work.problem)
            BigButton(title: app.words("next"), symbol: "checkmark", isBusy: work.isBusy, action: check).disabled(code.count < 6).accessibilityIdentifier("next")
            SampleButton(line: "sample_code") { code = SampleServer.code }
            BigButton(title: app.words("code_again"), symbol: "arrow.clockwise", kind: .quiet) { code = ""; work.run { try await app.api.requestCode(phone: phone) } }
            Notice(text: app.words("cheat1"))
        }
    }

    private func check() {
        work.run {
            guard try await app.api.signIn(phone: phone, code: code) else { return work.problem = "wrong_app" }
            steps = [.setPin]
        }
    }
}

/// Boxes for a code, so it is easy to see how many numbers are still missing. One hidden field takes the typing.
struct Digits: View {
    @Binding var text: String
    let count: Int
    let label: String
    var content: UITextContentType?
    var isSecret = false
    var id = ""
    @FocusState private var isTyping: Bool

    var body: some View {
        HStack(spacing: 8) {
            ForEach(0..<count, id: \.self) { i in
                let digit = i < text.count ? String(text[text.index(text.startIndex, offsetBy: i)]) : ""
                Text(isSecret && !digit.isEmpty ? "●" : digit).style(.heading, in: .en).foregroundStyle(Color.ink)
                    .frame(maxWidth: 58, minHeight: 64)
                    .frame(maxWidth: .infinity)
                    .background(Color.white, in: RoundedRectangle(cornerRadius: 8))
                    .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(isTyping && i == min(text.count, count - 1) ? Color.marigold : .peacock, lineWidth: isTyping && i == min(text.count, count - 1) ? 4 : 2))
            }
        }
        .accessibilityHidden(true)
        .overlay {
            TextField("", text: Binding(get: { text }, set: { text = Rules.onlyDigits($0, max: count) }))
                .keyboardType(.numberPad).textContentType(content).focused($isTyping)
                .foregroundStyle(.clear).tint(.clear)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .accessibilityLabel(label).accessibilityIdentifier(id)
        }
        .contentShape(Rectangle())
        .onTapGesture { isTyping = true }
        .environment(\.layoutDirection, .leftToRight)
    }
}

/// After the first sign-in: a PIN, for the day the SIM changes.
struct SetPinScreen: View {
    @EnvironmentObject var app: AppModel
    @StateObject private var work = Work()
    @State private var pin = ""
    @State private var again = ""

    var body: some View {
        Screen(title: { $0("pinset_h") }, picture: "secret", ground: .marigold, read: { [$0("pinset_p")] }) {
            Text(app.words("pinset_p")).style(.body).foregroundStyle(Color.ink)
            Text(app.words("pin")).style(.body, bold: true)
            Digits(text: $pin, count: 4, label: app.words("pin"), isSecret: true, id: "pin")
            Text(app.words("pin_again")).style(.body, bold: true)
            Digits(text: $again, count: 4, label: app.words("pin_again"), isSecret: true, id: "pin-again")
            WrongLine(key: work.problem)
            BigButton(title: app.words("save"), symbol: "lock.fill", isBusy: work.isBusy) {
                if !Rules.pinIsGood(pin) { return work.problem = "pin_simple" }
                if pin != again { return work.problem = "pin_differ" }
                work.run { try await app.api.setPin(pin); app.signedIn() }
            }
            .disabled(pin.count < 4 || again.count < 4)
            BigButton(title: app.words("later"), kind: .quiet) { app.signedIn() }.accessibilityIdentifier("later")
        }
        .navigationBarBackButtonHidden()
    }
}

struct UsePinScreen: View {
    @EnvironmentObject var app: AppModel
    @Binding var steps: [SignInFlow.Step]
    @StateObject private var work = Work()
    @State private var phone = ""
    @State private var pin = ""

    var body: some View {
        Screen(title: { $0("pinin_h") }, picture: "secret", ground: .marigold, back: { steps.removeLast() }, read: { [$0("phone_h"), $0("pin"), $0("forgot")] }) {
            Field(title: app.words("phone_h"), text: $phone, keyboard: .phonePad, content: .telephoneNumber, id: "phone")
            Text(app.words("pin")).style(.body, bold: true).foregroundStyle(Color.ink)
            Digits(text: $pin, count: 4, label: app.words("pin"), isSecret: true, id: "pin")
            WrongLine(key: work.problem)
            BigButton(title: app.words("m_signin"), symbol: "lock.open.fill", isBusy: work.isBusy) {
                guard let number = Rules.phone(phone) else { return work.problem = "bad_phone" }
                work.run {
                    guard try await app.api.signIn(phone: number, pin: pin) else { return work.problem = "wrong_app" }
                    app.signedIn()
                }
            }
            .disabled(pin.count < 4)
            SampleButton(line: "sample_btn") { phone = SampleServer.phone; pin = SampleServer.pin }
            BigButton(title: app.words("forgot"), kind: .quiet) { steps.append(.newPin) }
        }
    }
}

struct NewPinScreen: View {
    @EnvironmentObject var app: AppModel
    @Binding var steps: [SignInFlow.Step]
    @StateObject private var work = Work()
    @State private var phone = ""
    @State private var isSent = false
    @State private var isDone = false
    @State private var code = ""
    @State private var pin = ""

    var body: some View {
        Screen(title: { $0("reset_h") }, picture: "secret", ground: .marigold, back: { steps.removeLast() }, read: { [$0(isDone ? "pin_done" : "reset_p")] }) {
            if isDone {
                Notice(text: app.words("pin_done"), kind: .good)
                BigButton(title: app.words("m_signin")) { steps = [.usePin] }
            } else {
                Text(app.words("reset_p")).style(.body).foregroundStyle(Color.ink)
                Field(title: app.words("phone_h"), text: $phone, keyboard: .phonePad, content: .telephoneNumber, id: "phone").disabled(isSent)
                if isSent {
                    Text(app.words("otp_h")).style(.body, bold: true).foregroundStyle(Color.ink)
                    Digits(text: $code, count: 6, label: app.words("otp_h"), content: .oneTimeCode, id: "code")
                    Text(app.words("pin_new")).style(.body, bold: true).foregroundStyle(Color.ink)
                    Digits(text: $pin, count: 4, label: app.words("pin_new"), isSecret: true, id: "pin")
                }
                WrongLine(key: work.problem)
                if isSent {
                    BigButton(title: app.words("save"), symbol: "lock.fill", isBusy: work.isBusy) {
                        guard let number = Rules.phone(phone) else { return }
                        guard Rules.pinIsGood(pin) else { return work.problem = "pin_simple" }
                        work.run { try await app.api.resetPin(phone: number, code: code, pin: pin); isDone = true }
                    }
                    .disabled(code.count < 6 || pin.count < 4)
                    SampleButton(line: "sample_code") { code = SampleServer.code }
                } else {
                    BigButton(title: app.words("send_code"), symbol: "message.fill", isBusy: work.isBusy) {
                        guard let number = Rules.phone(phone) else { return work.problem = "bad_phone" }
                        work.run { try await app.api.requestCode(phone: number, forNewPin: true); isSent = true }
                    }
                    SampleButton(line: "sample_btn") { phone = SampleServer.phone }
                }
            }
        }
    }
}
