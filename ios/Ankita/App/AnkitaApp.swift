import SwiftUI

@main
struct AnkitaApp: App {
    @StateObject private var app = AppModel()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            Root()
                .environmentObject(app)
                .environment(\.layoutDirection, app.language.isRightToLeft ? .rightToLeft : .leftToRight)
                .preferredColorScheme(.light) // one look, for bright sun and cheap screens (BRAND.md)
                .tint(.peacock)
        }
        .onChange(of: phase) { now in
            if now == .background { app.speaker.stop() }
            if now == .active { app.findVoice() }
        }
    }
}

struct Root: View {
    @EnvironmentObject var app: AppModel

    var body: some View {
        ZStack {
            Color.white.ignoresSafeArea()
            if !app.hasLanguage || app.isChoosingLanguage {
                LanguageScreen()
            } else if !app.isSignedIn {
                SignInFlow()
            } else {
                Main()
            }
        }
    }
}

struct Main: View {
    @EnvironmentObject var app: AppModel

    var body: some View {
        NavigationStack(path: $app.path) {
            VStack(spacing: 0) {
                switch app.tab {
                case .benefits: HomeScreen()
                case .claims: ClaimsScreen()
                case .card: CardScreen()
                case .help: HelpScreen()
                }
                TabStrip()
            }
            .toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: Page.self) { page in
                Group {
                    switch page {
                    case .scheme(let code): SchemeScreen(code: code)
                    case .claim(let claim): ClaimScreen(claim: claim)
                    case .startClaim(let code): StartClaimScreen(code: code)
                    case .renewal: RenewalScreen()
                    case .nominee: NomineeScreen()
                    case .family: FamilyScreen()
                    case .details: DetailsScreen()
                    case .permissions: PermissionsScreen()
                    case .erasure: ErasureScreen()
                    case .ask: AskScreen()
                    }
                }
                .toolbar(.hidden, for: .navigationBar)
            }
        }
    }
}

/// The app draws its own top bar, and hiding the system's one also turns off "swipe from the edge to go back". This brings the swipe back.
extension UINavigationController: @retroactive UIGestureRecognizerDelegate {
    override open func viewDidLoad() {
        super.viewDidLoad()
        interactivePopGestureRecognizer?.delegate = self
    }

    public func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool { viewControllers.count > 1 }
}
