import XCTest

/// Walks through the app the way a tester would and keeps a picture of every screen.
final class ScreensTests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-fresh"]
        app.launch()
    }

    /// A picture of where a walk stopped, before anything else is lost.
    override func record(_ issue: XCTIssue) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot(), quality: .medium)
        a.name = "stopped here"
        a.lifetime = .keepAlways
        add(a)
        super.record(issue)
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: app.screenshot(), quality: .medium)
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    /// What is on the screen now. XCTest's own way of asking ends the test when a slow Mac leaves the simulated iPhone too busy to answer in time;
    /// this one can be asked again.
    private func look() -> XCUIElementSnapshot? { try? app.snapshot() }

    private func find(_ id: String, in part: XCUIElementSnapshot) -> XCUIElementSnapshot? { place(of: id, in: part, page: part.frame)?.thing }

    /// It, and the part of the screen it can be seen in: a page that scrolls goes under the bar at the top.
    private func place(of id: String, in part: XCUIElementSnapshot, page: CGRect) -> (thing: XCUIElementSnapshot, page: CGRect)? {
        if part.identifier == id { return (part, page) }
        let inner = part.elementType == .scrollView ? part.frame : page
        for child in part.children { if let found = place(of: id, in: child, page: inner) { return found } }
        return nil
    }

    /// Moves the page under a finger that stops before it lets go, so that nothing slides on. At the edge, where there are no buttons.
    private func move(up distance: CGFloat, in page: CGRect) {
        let start = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: page.minX + 10, dy: page.midY + distance / 2))
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -distance)), withVelocity: .slow, thenHoldForDuration: 0.3)
    }

    private func first(_ type: XCUIElement.ElementType, in part: XCUIElementSnapshot) -> XCUIElementSnapshot? {
        if part.elementType == type { return part }
        for child in part.children { if let found = first(type, in: child) { return found } }
        return nil
    }

    /// Touches the middle of it, once that is in sight and stands still: under the bar at the top and above the tabs or the keyboard.
    private func tap(_ id: String, line: UInt = #line) {
        let end = Date().addingTimeInterval(180)
        var before: CGPoint?
        var looks = 0
        while Date() < end {
            guard let screen = look() else { sleep(2); continue }
            if let (e, whole) = place(of: id, in: screen, page: screen.frame), !e.frame.isEmpty {
                var floor = whole.maxY
                if !id.hasPrefix("tab-"), let tabs = find("tab-help", in: screen) { floor = min(floor, tabs.frame.minY) }
                if let keys = first(.keyboard, in: screen), !keys.frame.isEmpty { floor = min(floor, keys.frame.minY) }
                let page = CGRect(x: whole.minX, y: whole.minY, width: whole.width, height: floor - whole.minY)
                let middle = CGPoint(x: e.frame.midX, y: e.frame.midY)
                if middle.y < page.maxY - 8, middle.y > page.minY + 8 {
                    if middle == before { return app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: middle.x, dy: middle.y)).tap() }
                    before = middle // a screen or the keyboard may still be sliding in
                    continue
                }
                before = nil
                move(up: min(200, max(-200, middle.y - page.midY)), in: page)
            } else {
                looks += 1
                if looks > 4 { move(up: 200, in: screen.frame) } else { sleep(1) } // what is far down is not made until it is needed
            }
        }
        XCTFail("no \(id)", line: line)
    }

    /// Types into it, and waits until all of it has arrived.
    private func enter(_ text: String, into id: String, line: UInt = #line) {
        tap(id, line: line)
        app.typeText(text)
        XCTAssertTrue(becomes { self.find(id, in: $0)?.value as? String == text }, "\(id) is not \(text)", line: line)
    }

    private func see(_ id: String, line: UInt = #line) { XCTAssertTrue(becomes { self.find(id, in: $0) != nil }, "no \(id)", line: line) }
    private func gone(_ id: String, line: UInt = #line) { XCTAssertTrue(becomes { self.find(id, in: $0) == nil }, "still \(id)", line: line) }

    private func becomes(_ isSo: (XCUIElementSnapshot) -> Bool) -> Bool {
        let end = Date().addingTimeInterval(180)
        while Date() < end {
            if let screen = look(), isSo(screen) { return true }
            sleep(1)
        }
        return false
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
        tap("scheme-FUNERAL_EXPENSES"); see("nominee"); XCTAssertFalse(app.buttons["start-claim"].exists, "a living worker is offered the money for their own funeral"); shot("05 for the family"); tap("back")
        tap("scheme-HOSPITAL"); see("start-claim"); shot("06 one benefit")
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
        tap("tab-benefits"); tap("scheme-HOSPITAL"); see("back")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "You have stopped this")).firstMatch.waitForExistence(timeout: 60), "nothing says why there is no benefit")
        gone("start-claim"); shot("18a stopped"); tap("back")
        tap("tab-card"); see("card"); tap("permissions")
        tap("allow-benefit_tracking"); see("agree-yes"); shot("18b what you say yes to"); tap("agree-yes")
        see("stop-benefit_tracking"); tap("back")
        tap("tab-help"); see("call-112"); shot("19 help")
        tap("tab-benefits"); tap("scheme-HOSPITAL"); see("start-claim"); tap("back")
        tap("ask"); see("q-need_help"); shot("20 ask")
        tap("q-need_help"); see("call-112")
        tap("tab-card"); tap("sign-out"); see("yes"); shot("21 sign out")
        tap("yes"); see("phone")
    }

    func testRenewalDueWorker() {
        tap("language-en")
        enter("6000000001", into: "phone")
        tap("send"); see("code"); enter("123456", into: "code")
        tap("next"); see("pin"); tap("later")
        see("scheme-FUNERAL_EXPENSES"); shot("22 renewal due")
    }

    func testWrongCode() {
        tap("language-en"); tap("sample"); tap("send"); see("code")
        enter("999999", into: "code")
        tap("next"); see("wrong"); shot("23 wrong code")
        tap("back"); tap("use-pin"); see("pin"); shot("24 use pin")
    }

    func testSharedPhone() {
        tap("language-en")
        enter("6000009001", into: "phone")
        tap("send"); see("code"); tap("sample"); tap("next")
        see("last"); shot("25 which card")
        enter("9999", into: "last")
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
        gone("delete") // said once, it cannot be said again, only taken back
        see("keep"); shot("33 waiting for staff")
        tap("keep"); see("delete")
    }

    /// Our staff asked, and the worker sees it first of all. In Tamil, whose words are the longest.
    func testStaffAskedToDelete() {
        tap("language-ta")
        enter("6000000002", into: "phone")
        see("send"); shot("33b number typed ta")
        tap("send"); see("code"); enter("123456", into: "code")
        tap("next"); see("pin"); tap("later")
        see("erasure-asked"); shot("34 staff asked ta")
        tap("erasure-asked"); see("keep"); shot("35 staff asked, more ta")
        tap("delete"); see("no"); shot("36 really delete ta"); tap("no")
        see("delete"); tap("back"); see("scheme-FUNERAL_EXPENSES")
        gone("erasure-asked")
    }

    private func walk(_ l: String) {
        signIn(l)
        shot("\(l) 1 benefits")
        tap("tab-card"); see("card"); shot("\(l) 2 card")
        tap("permissions"); see("stop-benefit_tracking"); shot("\(l) 3 permissions"); tap("back")
        tap("tab-help"); see("call-112"); shot("\(l) 4 help")
        tap("tab-benefits"); see("scheme-PENSION"); tap("scheme-DEATH_NATURAL"); see("nominee"); shot("\(l) 5 one benefit")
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
