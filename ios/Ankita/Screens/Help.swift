import SwiftUI

/// People to talk to. Works without signal: every button is a plain phone call, and iPhone asks before it dials.
struct HelpScreen: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.openURL) private var openURL

    var body: some View {
        Screen(title: { $0("m_help") }, picture: "help", read: { w in
            [w.language.brand, Contacts.phone == nil ? w("help_us_wait") : w("call_us"), w("help_board"), w("help_board_p"), w("help_office"), w("help_free"), w("help_112"), w("help_181"), w("help_1930"), w("sign_cheat")]
        }) {
            Card {
                Text(app.language.brand).style(.sub)
                if let phone = Contacts.phone { BigButton(title: app.words("call_us"), symbol: "phone.fill") { call(phone) } }
                if let whatsapp = Contacts.whatsapp {
                    BigButton(title: app.words("whatsapp"), symbol: "message.fill", kind: .quiet) { openURL(URL(string: "https://wa.me/\(whatsapp)")!) }
                }
                if Contacts.phone == nil { Text(app.words("help_us_wait")).style(.body) }
            }
            .foregroundStyle(Color.ink)
            Card {
                HStack(spacing: 12) {
                    Picture(name: "board", size: 56)
                    Text(app.words("help_board")).style(.sub)
                }
                Text(app.words("help_board_p")).style(.body)
                ForEach(Contacts.boardOffice, id: \.1) { shown, number in
                    NumberButton(line: app.words("help_office"), shown: shown) { call(number) }
                }
                NumberButton(line: app.words("help_free"), shown: Contacts.boardFree.0) { call(Contacts.boardFree.1) }
            }
            .foregroundStyle(Color.ink)
            ForEach([("accident", "help_112", "112"), ("woman", "help_181", "181"), ("cheat", "help_1930", "1930")], id: \.2) { picture, line, number in
                Row(picture: picture, title: app.words(line)) { call(number) } detail: {
                    Text(number).style(.title, in: .en).foregroundStyle(Color.brick)
                }
                .accessibilityIdentifier("call-\(number)")
            }
            Notice(text: app.words("sign_cheat"))
            Card {
                Text(app.words("help_complaint")).style(.sub)
                if let officer = Contacts.complaintOfficer {
                    Text(officer.name).style(.body)
                    BigButton(title: app.words("call_us"), symbol: "phone.fill", kind: .quiet) { call(officer.phone) }
                } else { Text(app.words("help_complaint_wait")).style(.body) }
            }
            .foregroundStyle(Color.ink)
            Text(app.words("notgov")).style(.small).foregroundStyle(Color.soft)
        }
    }

    private func call(_ number: String) { if let url = URL(string: "tel:" + number) { openURL(url) } }
}

private struct NumberButton: View {
    let line: String?
    let shown: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Image(systemName: "phone.fill").font(.system(size: 20, weight: .bold))
                VStack(alignment: .leading, spacing: 0) {
                    if let line { Text(line).style(.small) }
                    Text(shown).style(.sub, in: .en).environment(\.layoutDirection, .leftToRight)
                }
                Spacer(minLength: 0)
            }
            .foregroundStyle(Color.peacock)
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(Press())
    }
}
