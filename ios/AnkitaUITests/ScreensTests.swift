import XCTest

/// Walks through the app the way a tester would and keeps a picture of every screen.
final class ScreensTests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-fresh"]
        app.launch()
        untilItAnswers()
    }

    /// On a slow Mac the simulated iPhone can take minutes to say what is on its screen, and a plain look would fail the test meanwhile.
    /// This asks again until it answers; what is on the screen is still checked by each test.
    private func untilItAnswers() { app.untilItAnswers(within: 360) }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: app.screenshot(), quality: .medium)
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private func find(_ id: String) -> XCUIElement { app.descendants(matching: .any)[id].firstMatch }

    @discardableResult private func tap(_ id: String, line: UInt = #line) -> XCUIElement {
        untilItAnswers()
        let e = find(id)
        // Tiles further down are made only when they come into view, so look further down after a while
        for i in 0..<20 where !e.waitForExistence(timeout: 1) { if i > 2 { app.swipeUp(velocity: .slow) } }
        XCTAssertTrue(e.exists, "no \(id)", line: line)
        var tries = 0
        while !e.isHittable && tries < 8 { app.swipeUp(velocity: .slow); tries += 1 }
        e.tap()
        return e
    }

    private func see(_ id: String, line: UInt = #line) {
        untilItAnswers()
        XCTAssertTrue(find(id).waitForExistence(timeout: 60), "no \(id)", line: line)
    }

    private func signIn(_ language: String, shots: Bool = false) {
        see("language-\(language)")
        if shots { shot("01 language") }
        tap("language-\(language)")
        see("phone")
        if shots { shot("02 phone") }
        tap("sample")
        tap("send")
        see("code")
        tap("sample")
        if shots { shot("03 code") }
        tap("next")
        see("pin")
        if shots { shot("04 pin") }
        tap("later")
        see("scheme-FUNERAL_EXPENSES")
    }

    func testEveryScreen() {
        signIn("en", shots: true)
        see("listen")
        shot("05 benefits")
        tap("scheme-FUNERAL_EXPENSES"); see("start-claim"); shot("06 one benefit")
        tap("start-claim"); see("yes"); shot("07 start a claim")
        tap("yes"); see("back"); sleep(1); shot("08 one claim")
        tap("back"); see("start-claim"); sleep(1); shot("09 claims")
    }

    func testCard() {
        signIn("en")
        tap("tab-card"); see("card"); shot("10 card")
        tap("nominee"); see("change"); shot("11 nominee")
        tap("change"); see("add"); shot("12 change nominee")
        tap("add")
        tap("save"); see("wrong"); shot("13 nominee problems")
        tap("back"); see("change"); tap("back")
        tap("family"); sleep(1); shot("14 family"); tap("back")
        tap("renewal"); sleep(1); shot("15 renewal"); tap("back")
        tap("details"); see("address"); shot("16 details"); tap("back")
        see("card"); shot("16b card menu")
    }

    func testPermissionsAndHelp() {
        signIn("en")
        tap("tab-card"); see("card")
        tap("permissions"); see("stop-benefit_tracking"); shot("17 permissions")
        tap("stop-benefit_tracking"); see("yes"); shot("18 stop"); tap("yes")
        see("allow-benefit_tracking"); tap("back")
        tap("tab-help"); see("call-112"); shot("19 help")
        tap("tab-benefits"); see("notice")
        tap("ask"); see("q-need_help"); shot("20 ask")
        tap("q-need_help"); see("call-112")
        tap("tab-card"); tap("sign-out"); see("yes"); shot("21 sign out")
        tap("yes"); see("phone")
    }

    func testRenewalDueWorker() {
        tap("language-en")
        let phone = tap("phone")
        phone.typeText("6000000001")
        tap("send"); see("code"); tap("code").typeText("123456")
        tap("next"); see("pin"); tap("later")
        see("scheme-FUNERAL_EXPENSES"); shot("22 renewal due")
    }

    func testWrongCode() {
        tap("language-en"); tap("sample"); tap("send"); see("code")
        tap("code").typeText("999999")
        tap("next"); see("wrong"); shot("23 wrong code")
        tap("back"); tap("use-pin"); see("pin"); shot("24 use pin")
    }

    func testSharedPhone() {
        tap("language-en")
        tap("phone").typeText("6000009001")
        tap("send"); see("code"); tap("sample"); tap("next")
        see("last"); shot("25 which card")
        tap("last").typeText("9999")
        tap("next"); see("wrong"); tap("sample"); tap("next")
        see("pin"); tap("later"); see("scheme-FUNERAL_EXPENSES")
        tap("tab-card"); see("card"); shot("26 card and camps")
        app.swipeUp(); sleep(1); shot("27 camps")
    }

    func testWithoutAPhone() {
        tap("language-hi"); tap("staff-code"); see("code"); tap("sample"); shot("28 staff code"); tap("next")
        see("pin"); tap("later"); see("scheme-FUNERAL_EXPENSES")
        tap("tab-card"); tap("sign-out"); tap("yes")
        tap("use-pin"); tap("use-card"); see("card-number"); tap("sample"); shot("29 card number and PIN"); tap("sign-in")
        see("scheme-FUNERAL_EXPENSES")
    }

    /// Asks twice, and keeping the record is there every time.
    func testDeleteMyRecord() {
        signIn("en")
        tap("tab-card"); tap("permissions"); tap("erasure"); see("keep"); shot("30 delete everything")
        tap("delete"); see("no"); shot("31 really delete"); tap("no")
        see("notice"); shot("32 kept")
        tap("delete"); tap("yes")
        XCTAssertTrue(find("delete").waitForNonExistence(timeout: 60)) // said once, it cannot be said again, only taken back
        see("keep"); shot("33 waiting for staff")
        tap("keep"); see("delete")
    }

    /// Our staff asked, and the worker sees it first of all. In Tamil, whose words are the longest.
    func testStaffAskedToDelete() {
        tap("language-ta")
        tap("phone").typeText("6000000002")
        tap("send"); see("code"); tap("code").typeText("123456")
        tap("next"); see("pin"); tap("later")
        see("erasure-asked"); shot("34 staff asked ta")
        tap("erasure-asked"); see("keep"); shot("35 staff asked, more ta")
        tap("delete"); see("no"); shot("36 really delete ta"); tap("no")
        see("delete"); tap("back"); see("scheme-FUNERAL_EXPENSES")
        XCTAssertTrue(find("erasure-asked").waitForNonExistence(timeout: 60))
    }

    private func walk(_ l: String) {
        signIn(l)
        shot("\(l) 1 benefits")
        tap("tab-card"); see("card"); shot("\(l) 2 card")
        tap("permissions"); see("stop-benefit_tracking"); shot("\(l) 3 permissions"); tap("back")
        tap("tab-help"); see("call-112"); shot("\(l) 4 help")
        tap("tab-benefits"); see("scheme-PENSION"); tap("scheme-DEATH_NATURAL"); see("start-claim"); shot("\(l) 5 one benefit")
    }

    func testTelugu() { walk("te") }
    func testHindi() { walk("hi") }
    func testUrdu() { walk("ur") }
    func testOdia() { walk("or") }
    func testBhojpuri() { walk("bho") }
    func testKannada() { walk("kn") }
    func testTamil() { walk("ta") }

    /// The largest text a phone offers without its accessibility sizes: nothing may be cut off or fall off the screen.
    func testLargeText() {
        app.terminate()
        app.launchArguments = ["-fresh", "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryXXXL"]
        app.launch()
        untilItAnswers()
        signIn("te"); shot("large text te")
        tap("tab-card"); see("card"); shot("large text te card")
    }
}

/// Run by itself before the walks, and nothing is checked: the first test on a Mac that has just started is so slow that it would fail for that alone.
final class WarmUp: XCTestCase {
    func testOpenTheApp() {
        let app = XCUIApplication()
        app.launchArguments = ["-fresh"]
        for _ in 0..<2 {
            app.launch()
            app.untilItAnswers(within: 240)
        }
    }
}

private extension XCUIApplication {
    func untilItAnswers(within seconds: TimeInterval) {
        let end = Date().addingTimeInterval(seconds)
        while Date() < end {
            if (try? snapshot()) != nil { return }
            sleep(5)
        }
    }
}
