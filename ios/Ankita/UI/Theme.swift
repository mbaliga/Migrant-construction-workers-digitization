import SwiftUI

/// Ankita's colours, from site/BRAND.md.
extension Color {
    static let peacock = Color(red: 0x0b / 255, green: 0x55 / 255, blue: 0x63 / 255)
    static let deep = Color(red: 0x06 / 255, green: 0x34 / 255, blue: 0x3e / 255)
    static let marigold = Color(red: 0xff / 255, green: 0xb7 / 255, blue: 0x1b / 255)
    static let brick = Color(red: 0xc4 / 255, green: 0x43 / 255, blue: 0x2a / 255)
    static let mist = Color(red: 0xe4 / 255, green: 0xf0 / 255, blue: 0xef / 255)
    static let ink = Color(red: 0x12 / 255, green: 0x27 / 255, blue: 0x2c / 255)
    static let soft = Color(red: 0x47 / 255, green: 0x62 / 255, blue: 0x6a / 255)
    static let line = Color(red: 0xc6 / 255, green: 0xdb / 255, blue: 0xd9 / 255)
    static let sky = Color(red: 0x9f / 255, green: 0xd8 / 255, blue: 0xea / 255)
    static let cream = Color(red: 0xff / 255, green: 0xf6 / 255, blue: 0xdf / 255)
    static let note = Color(red: 0xff / 255, green: 0xf3 / 255, blue: 0xd1 / 255)
}

/// The sizes of the website on a phone. Nothing is smaller than 15.
enum Style {
    case title, heading, sub, button, body, small

    var size: CGFloat {
        switch self {
        case .title: 32
        case .heading: 25
        case .sub: 21
        case .button: 20
        case .body: 19
        case .small: 16
        }
    }

    var isBold: Bool { self != .body && self != .small }
}

enum Lettering {
    private static func file(_ l: Language) -> String {
        switch l {
        case .te: "AnekTelugu"
        case .hi, .bho: "AnekDevanagari"
        case .ur: "AnkitaNastaliq"
        case .or: "AnekOdia"
        case .kn: "AnekKannada"
        case .ta: "AnekTamil"
        case .en: "AnekLatin"
        }
    }

    /// Anek for every script but Urdu, which is Noto Nastaliq. A letter from another script (a name, an IFSC code) comes from Anek Latin.
    /// Text grows with the phone's own text size, up to one and a half times.
    static func font(_ style: Style, _ l: Language, bold: Bool? = nil) -> UIFont {
        let bold = bold ?? style.isBold
        var size = style.size
        if l == .ur { size *= style.isBold ? 0.86 : 0.94 }
        if l == .ta && style.isBold { size *= 0.86 }
        if l == .kn && style == .title { size *= 0.9 }
        let cut = l != .ur && bold ? "Bold" : "Medium"
        let latin = UIFontDescriptor(name: bold ? "AnekLatin-Bold" : "AnekLatin-Medium", size: size)
        let d = UIFontDescriptor(name: "\(file(l))-\(cut)", size: size).addingAttributes([.cascadeList: [latin]])
        return UIFontMetrics(forTextStyle: .body).scaledFont(for: UIFont(descriptor: d, size: size), maximumPointSize: size * 1.5)
    }

    /// A size at which the longest word still fits the width, so that no word is broken in the middle.
    static func fitting(_ words: String, _ width: CGFloat, _ font: UIFont) -> UIFont {
        let widest = words.split(separator: " ").map { (String($0) as NSString).size(withAttributes: [.font: font]).width }.max() ?? 0
        return widest > width ? font.withSize(font.pointSize * width / widest) : font
    }

    static func gap(_ style: Style, _ l: Language) -> CGFloat {
        switch l {
        case .ur, .te, .kn: 0
        default: style.isBold ? 0 : 3
        }
    }
}

private struct Styled: ViewModifier {
    @EnvironmentObject var app: AppModel
    @Environment(\.dynamicTypeSize) private var size // read so that text is measured again when the phone's text size changes
    let style: Style
    let bold: Bool?
    let language: Language?

    func body(content: Content) -> some View {
        let l = language ?? app.language
        content
            .font(Font(Lettering.font(style, l, bold: bold)))
            .lineSpacing(Lettering.gap(style, l))
            .fixedSize(horizontal: false, vertical: true)
    }
}

extension View {
    func style(_ s: Style, bold: Bool? = nil, in language: Language? = nil) -> some View { modifier(Styled(style: s, bold: bold, language: language)) }
}
