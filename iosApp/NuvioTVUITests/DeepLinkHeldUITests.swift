import XCTest

/// A link that arrives before a profile is entered, through the app's real `onOpenURL` (the
/// `-debug.openDeepLink` hook the other legs use fires only after entry): it waits at the picker,
/// opens once the profile is picked, and opens once only.
final class DeepLinkHeldUITests: XCTestCase {
    private let link = URL(string: "nuviotv://title?id=tt1160419&type=movie&name=Dune")!

    override func setUpWithError() throws { continueAfterFailure = false }

    private func app() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-debug.rememberLastProfile", "NO", "-detail_trailer_autoplay", "NO"]
        return app
    }

    private func picker(_ app: XCUIApplication) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
    }

    private func assertHeldThenOpensOnce(_ app: XCUIApplication) {
        let cover = app.staticTexts["deeplink_cover"]
        XCTAssertTrue(picker(app).waitForExistence(timeout: 90), "the profile picker never appeared")
        XCTAssertTrue(app.staticTexts["deeplink_held"].waitForExistence(timeout: 10), "the link never reached the app")
        XCTAssertFalse(cover.waitForExistence(timeout: 4), "the link opened before a profile was picked")
        DetailEntryRoute.selectChrisTile(self, app, timeout: 5)
        XCTAssertTrue(cover.waitForExistence(timeout: 30), "the held link never opened")
        XCTAssertTrue(app.buttons["detail_action_play"].waitForExistence(timeout: 30), "the link opened no title page")
        XCUIRemote.shared.press(.menu)
        XCTAssertTrue(cover.waitForNonExistence(timeout: 10), "Menu closes the page")
        XCTAssertFalse(cover.waitForExistence(timeout: 5), "the link opened a second time")
    }

    /// The app is started by the link: it arrives while the stored session is still being restored.
    func testALinkThatLaunchesTheAppOpensAfterThePick() {
        let app = app()
        app.terminate()
        app.open(link)
        assertHeldThenOpensOnce(app)
    }

    /// The link arrives with the picker already up.
    func testALinkAtThePickerOpensAfterThePick() {
        let app = app()
        app.launch()
        XCTAssertTrue(picker(app).waitForExistence(timeout: 90), "the profile picker never appeared")
        // Through the system: `app.open` would restart the app and make this the test above.
        XCUIDevice.shared.system.open(link)
        XCTAssertTrue(picker(app).exists, "the app was restarted: the link did not reach the running picker")
        assertHeldThenOpensOnce(app)
    }
}
