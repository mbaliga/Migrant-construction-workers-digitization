import SwiftUI

/// A picture from the brand's own set: tools and things, never people. The words beside it say the same thing, so VoiceOver skips it.
/// It stands straight on the page. One that has only a colour square, because it is always a tile of a list, shows that.
struct Picture: View {
    let name: String
    var size: CGFloat = 84

    var body: some View {
        if Picture.standsAlone(name) {
            Image("p-" + name).resizable().scaledToFit().frame(width: size, height: size).accessibilityHidden(true)
        } else {
            Image("tile-" + name).resizable().frame(width: size, height: size).clipShape(RoundedRectangle(cornerRadius: size * 0.12)).accessibilityHidden(true)
        }
    }

    static func standsAlone(_ name: String) -> Bool { UIImage(named: "p-" + name) != nil }
}

/// Peacock button for the main thing to do; white with an edge for the others. Always at least 60 points tall, for gloves and wet hands.
struct BigButton: View {
    enum Kind { case main, quiet, warning }
    let title: String
    var symbol: String?
    var kind = Kind.main
    var isBusy = false
    let action: () -> Void
    @Environment(\.isEnabled) private var isEnabled

    var body: some View {
        Button(action: action) {
            HStack(spacing: 12) {
                if isBusy { ProgressView().tint(ink) } else if let symbol { Image(systemName: symbol).font(.system(size: 21, weight: .bold)) }
                Text(title).style(.button).multilineTextAlignment(.center)
            }
            .foregroundStyle(ink)
            .padding(.horizontal, 20).padding(.vertical, 10)
            .frame(maxWidth: .infinity, minHeight: 60)
            .background(ground, in: RoundedRectangle(cornerRadius: 8))
            .overlay { if kind == .quiet { RoundedRectangle(cornerRadius: 8).strokeBorder(Color.peacock, lineWidth: 2) } }
            .opacity(isEnabled || isBusy ? 1 : 0.45)
        }
        .buttonStyle(Press())
        .disabled(isBusy)
    }

    private var ink: Color { kind == .quiet ? .peacock : .white }
    private var ground: Color {
        switch kind {
        case .main: .peacock
        case .quiet: .white
        case .warning: .brick
        }
    }
}

struct Press: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.brightness(configuration.isPressed ? -0.06 : 0).scaleEffect(configuration.isPressed ? 0.985 : 1)
    }
}

/// A big picture in its colour square over a few words.
struct Tile: View {
    let picture: String
    let title: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 0) {
                Image("tile-" + picture).resizable().scaledToFit().fixedSize(horizontal: false, vertical: true) // as wide as the tile
                Text(title).style(.body, bold: true).multilineTextAlignment(.center).foregroundStyle(Color.ink)
                    .padding(.horizontal, 8).padding(.vertical, 12)
                    .frame(maxWidth: .infinity, minHeight: 60, maxHeight: .infinity)
            }
            .background(Color.mist)
            .clipShape(RoundedRectangle(cornerRadius: 10))
        }
        .buttonStyle(Press())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityAddTraits(.isButton)
    }
}

struct Tiles<Content: View>: View {
    @ViewBuilder let content: Content
    var body: some View {
        LazyVGrid(columns: [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)], spacing: 12) { content }
    }
}

/// Where a scheme stands: a sign and words, never colour alone.
struct StateTag: View {
    let state: SchemeState
    let text: String

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 7) {
            Image(systemName: symbol).font(.system(size: 15, weight: .bold))
            Text(text).style(.small, bold: true)
        }
        .foregroundStyle(ink)
        .padding(.horizontal, 10).padding(.vertical, 5)
        .background(ground, in: RoundedRectangle(cornerRadius: 6))
    }

    private var symbol: String {
        switch state {
        case .renewalDue: "exclamationmark.triangle.fill"
        case .claimInProgress: "hourglass"
        case .active: "checkmark"
        case .family: "person.2.fill"
        case .unlocksOn: "calendar"
        case .claimed: "checkmark.circle"
        case .notEligible: "minus"
        case .unknown: "questionmark"
        }
    }

    private var ground: Color {
        switch state {
        case .renewalDue: .brick
        case .active: .peacock
        case .claimInProgress: .marigold
        default: .white
        }
    }

    private var ink: Color {
        switch state {
        case .renewalDue, .active: .white
        case .claimInProgress: .ink
        default: .soft
        }
    }
}

/// A line with a sign in front, for something that went wrong or is worth knowing.
struct Notice: View {
    enum Kind { case wrong, know, good }
    let text: String
    var kind = Kind.know

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Image(systemName: kind == .wrong ? "exclamationmark.triangle.fill" : kind == .good ? "checkmark.circle.fill" : "info.circle.fill")
                .font(.system(size: 20, weight: .bold))
                .foregroundStyle(kind == .wrong ? Color.brick : .peacock)
            Text(text).style(.body).foregroundStyle(Color.ink)
            Spacer(minLength: 0)
        }
        .padding(14)
        .background(kind == .good ? Color.mist : .note, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier(kind == .wrong ? "wrong" : "notice")
    }
}

/// A question with a large box for the answer.
struct Field: View {
    let title: String
    @Binding var text: String
    var keyboard = UIKeyboardType.default
    var content: UITextContentType?
    var isSecret = false
    var isWide = false
    var id = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title).style(.body, bold: true).foregroundStyle(Color.ink).accessibilityHidden(true)
            Group {
                if isSecret { SecureField("", text: $text) } else if isWide { TextField("", text: $text, axis: .vertical).lineLimit(2...5) } else { TextField("", text: $text) }
            }
            .style(.sub, bold: false)
            .keyboardType(keyboard)
            .textContentType(content)
            .focused($isTyping)
            .onChange(of: text) { if content == .telephoneNumber, Rules.isWholePhone($0) { isTyping = false } } // the number keyboard has no key that closes it, and hides the next button
            .autocorrectionDisabled()
            .environment(\.layoutDirection, isNumber ? .leftToRight : layout)
            .foregroundStyle(Color.ink)
            .padding(.horizontal, 16).padding(.vertical, 12)
            .frame(minHeight: 60)
            .background(Color.white, in: RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.peacock, lineWidth: 2))
            .accessibilityLabel(title)
            .accessibilityIdentifier(id)
        }
    }

    @FocusState private var isTyping: Bool
    @Environment(\.layoutDirection) private var layout
    private var isNumber: Bool { keyboard != .default }
}

/// How far a claim has come: treads that climb, like the ladder in the mark. The last one is the money.
struct Climb: View {
    let status: String

    private var reached: Int {
        switch status {
        case "draft": 1
        case "filed": 2
        case "under_review": 3
        case "paid": 4
        default: 3
        }
    }

    var body: some View {
        HStack(alignment: .bottom, spacing: 6) {
            ForEach(1..<5) { i in
                VStack(spacing: 4) {
                    if i == reached {
                        Image(systemName: status == "rejected" ? "xmark" : status == "paid" ? "checkmark" : "hourglass")
                            .font(.system(size: 22, weight: .bold)).foregroundStyle(status == "rejected" ? Color.brick : .deep)
                    }
                    Rectangle().fill(i <= reached ? (status == "rejected" && i == reached ? Color.brick : .marigold) : .line)
                        .frame(height: 9 + CGFloat(i - 1) * 9)
                }
                .frame(maxWidth: .infinity)
            }
        }
        .frame(height: 66, alignment: .bottom)
        .accessibilityHidden(true)
    }
}

/// Lines that end in a small marigold tread, as on the website.
struct Card<Content: View>: View {
    @ViewBuilder let content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 10) { content }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.mist, in: RoundedRectangle(cornerRadius: 10))
    }
}
