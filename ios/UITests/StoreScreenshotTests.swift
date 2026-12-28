import XCTest

/// Captures the App Store screenshots: every screen in every app language, from the demo
/// world (no ads, no permission prompts). Run by .github/workflows/screenshots.yml, which
/// passes SCREENSHOT_DIR (as TEST_RUNNER_SCREENSHOT_DIR) and sets a clean status bar.
final class StoreScreenshotTests: XCTestCase {
    private let languages = [("en", "en_US"), ("he", "he_IL"), ("ar", "ar_SA"), ("ru", "ru_RU")]
    private let screens = [
        ("01-home", "home"),
        ("02-person", "person:maya"),
        ("03-wrapped", "wish:w4:maya"),
        ("04-my-list", "myList"),
        ("05-dates", "dates"),
        ("06-circles", "circles"),
    ]

    override func setUp() {
        continueAfterFailure = true
    }

    func testCaptureStoreScreenshots() throws {
        let root = URL(fileURLWithPath: ProcessInfo.processInfo.environment["SCREENSHOT_DIR"] ?? NSTemporaryDirectory())
        // The very first launch on a fresh simulator is slow (it once left the first screenshot an
        // empty screen). Launch once without capturing, and let the demo photos download and cache.
        for route in ["person:maya", "myList"] {
            let warmUp = launch(route: route, language: "en", locale: "en_US")
            sleep(8)
            warmUp.terminate()
        }
        for (language, locale) in languages {
            let folder = root.appendingPathComponent(language)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            for (name, route) in screens {
                let app = launch(route: route, language: language, locale: locale)
                // Wait for the app itself (its tab bar), not a fixed time: a screenshot taken while
                // the app is still starting is just the empty background.
                XCTAssertTrue(app.tabBars.firstMatch.waitForExistence(timeout: 60), "\(language) \(name): the app never showed its tabs")
                // Then let navigation, photos and the wrap animation settle.
                sleep(5)
                let png = XCUIScreen.main.screenshot().pngRepresentation
                try png.write(to: folder.appendingPathComponent("\(name).png"))
                let attachment = XCTAttachment(data: png, uniformTypeIdentifier: "public.png")
                attachment.name = "\(language)-\(name)"
                attachment.lifetime = .keepAlways
                add(attachment)
                app.terminate()
            }
        }
    }

    private func launch(route: String, language: String, locale: String) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = [
            "-screenshots", "YES",
            "-screen", route,
            "-AppleLanguages", "(\(language))",
            "-AppleLocale", locale,
        ]
        app.launch()
        return app
    }
}
