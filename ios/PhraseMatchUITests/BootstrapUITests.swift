import Foundation
import XCTest

/// Launch smoke tests: the installed app launches, and shows the screen the settings value it
/// starts from says it should. The last group walks the lookup surface itself (GH-67): typing
/// and pasting start nothing, an explicit submission of refused input validates without
/// touching the input, the keyboard's search key and the Look up button submit through the
/// same path, and Cancel interrupts a live lookup — that last one against a hanging endpoint
/// the test owns, so the mid-flight window is a state the test controls, not luck.
///
/// `@MainActor` because `XCUIApplication` and its element queries are main-actor-isolated, and
/// Swift 6 rejects the unsynchronized access otherwise.
///
/// Three launches and three starting points:
///
/// - the defaults the installed app really has, which is the launched-app proof of AC1: a first
///   run on the Debug simulator has a backend, and the lookup screen is on screen;
/// - a cleared backend forced by launch argument, which is the state a physical device with no
///   configured backend is in — nothing would default it, because a device's default is nil — and
///   which needs neither an App Group container nor a developer team;
/// - the loopback development backend forced by launch argument, from which the Settings screen
///   is walked end to end: prefilled with the address it was handed, refusing a bad one, retiring
///   when the field is cleared, and configuring the app again when a good one is saved.
///
/// The forced values are launch arguments — `-<versioned settings key> <json>` — read by
/// `SettingsStore` in a Debug build, so each test states the starting point it needs instead of
/// inheriting one from the test before it, and instead of writing app defaults that the next test
/// would then have to undo. The pair is read from the argument list rather than from
/// `UserDefaults`: Foundation's argument-domain parser keeps plain words and numbers but drops a
/// value that looks to it like a property list, which a JSON settings value is, so the defaults
/// route answers nil for exactly this value. `SettingsStore.launchArgumentOverride` is the
/// documented seam, and it is read once at launch — saving during the launch writes what the user
/// chose, and the next launch without arguments sees the stored value again.
///
/// The two forced cases never save. The Settings walk does: it clears the address, then saves
/// loopback plus English. That walk restores the Debug simulator default — loopback and
/// Both — before it finishes, so a later plain launch still finds the fresh-install settings
/// AC1 describes, whatever order XCTest runs the three in. XCTest may leave one test's app
/// process running for the next, and launch arguments die with the process, so every launch
/// here stops a running process first: a plain launch that attached to the previous test's
/// process would carry that test's starting point.
@MainActor
final class BootstrapUITests: XCTestCase {
    /// The versioned settings key, duplicated here on purpose: a UI test target cannot import the
    /// app module, and if the key ever changes the launch arguments stop overriding anything and
    /// the forced cases fail loudly instead of quietly testing the wrong state.
    private static let settingsKey = "dev.phrasematch.ios.settings.v1"

    /// "No backend configured" as the app stores it: an address the user cleared.
    private static let clearedSettingsJSON = #"{"targets":"both"}"#

    /// The development backend a simulator reaches without leaving the machine.
    private static let loopbackAddress = "http://127.0.0.1:8080"
    private static let loopbackSettingsJSON =
        #"{"baseURL":"http://127.0.0.1:8080","targets":"both"}"#

    /// AC1's launched-app half: the installed app, launched with nothing forced, draws the
    /// lookup screen, which means the settings it found named a backend.
    func testLaunchExposesLookupInput() {
        let app = XCUIApplication()
        stopIfRunning(app)
        app.launch()

        // Identifier lookup, not positional or type-based: the element is
        // SwiftUI-rendered, so its element type may change while the
        // `lookup.input` identifier must not.
        let input = app.descendants(matching: .any).matching(identifier: "lookup.input").firstMatch
        XCTAssertTrue(
            input.waitForExistence(timeout: 30),
            "the launched app must expose an element identified by lookup.input"
        )
    }

    /// GH-72 AC5 and AC8: the largest accessibility text size the system
    /// offers still reaches the lookup field and the primary action — the
    /// screen scrolls and lays out instead of clipping, and the controls keep
    /// their unchanged identifiers and localized accessible names.
    ///
    /// The size category is forced with the system's own launch argument
    /// (`-UIPreferredContentSizeCategoryName`), so the test states the
    /// starting point it needs instead of inheriting the simulator's setting.
    func testAccessibilityContentSizeKeepsLookupControlsReachable() {
        let app = XCUIApplication()
        stopIfRunning(app)
        app.launchArguments = ["-\(Self.settingsKey)", Self.loopbackSettingsJSON,
                               "-UIPreferredContentSizeCategoryName",
                               "UICTContentSizeCategoryAccessibilityXXXL"]
        app.launch()

        let input = element(app, "lookup.input")
        XCTAssertTrue(input.waitForExistence(timeout: 30),
                      "the accessibility text size must still show the lookup field")

        // The primary action keeps its unchanged identifier, and its
        // localized accessible name — the visible label is the name a screen
        // reader announces (GH-72 AC1).
        let submit = element(app, "lookup.submit")
        XCTAssertTrue(submit.waitForExistence(timeout: 10),
                      "the primary action must still exist at the accessibility text size")
        XCTAssertTrue(app.buttons["Look up"].firstMatch.exists,
                      "the primary action must carry its localized accessible name")
        XCTAssertTrue(submit.isHittable,
                      "the primary action must remain reachable at the accessibility text size")

        // Reachable means usable, not merely present: the field accepts input
        // at this size.
        enter(Self.examplePhrase, in: input)
        XCTAssertEqual(input.value as? String, Self.examplePhrase,
                       "the accessibility-size field must accept input")

        // The settings form is taller than the screen at this size, and its
        // rows are lazy: a row only enters the hierarchy once it has scrolled
        // near the screen. Its Save must still be reachable by scrolling
        // (GH-72 AC5): swipe until the Save row exists and is hittable, at
        // most five times.
        let settingsAction = element(app, "settings.action")
        XCTAssertTrue(settingsAction.waitForExistence(timeout: 10),
                      "the Settings action must exist at the accessibility text size")
        settingsAction.tap()
        let address = element(app, "settings.address")
        XCTAssertTrue(address.waitForExistence(timeout: 30),
                      "the Settings screen must open at the accessibility text size")
        let save = element(app, "settings.save")
        var swipes = 0
        while !(save.exists && save.isHittable) && swipes < 5 {
            app.swipeUp()
            swipes += 1
        }
        XCTAssertTrue(save.exists && save.isHittable,
                      "the settings Save must become hittable by scrolling at the accessibility text size")
    }

    /// GH-72 AC4: the hit areas of the interactive controls are measured on
    /// the rendered UI, not read from the source: at the default text size the
    /// primary action, the settings address field, Save and visibility picker
    /// each occupy at least 44 points, and the primary action at least 44
    /// points wide. The history screen's scope picker was measured here too,
    /// until GH-294 removed it: the screen now opens on the device's own list,
    /// which is what this test reaches and confirms.
    func testInteractiveControlsMeasureAtLeastFortyFourPoints() {
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the lookup screen must be on screen")

        let submit = element(app, "lookup.submit")
        XCTAssertTrue(submit.waitForExistence(timeout: 10), "the Look up button must exist")
        XCTAssertGreaterThanOrEqual(submit.frame.width, 44,
                                    "the Look up button must be at least 44 points wide")
        XCTAssertGreaterThanOrEqual(submit.frame.height, 44,
                                    "the Look up button must be at least 44 points tall")

        // The settings screen's address field, Save action and visibility
        // picker. Saving the unchanged loopback configuration closes the
        // screen the way a user's save does, leaving the lookup screen to open history from.
        let settingsAction = element(app, "settings.action")
        XCTAssertTrue(settingsAction.waitForExistence(timeout: 10),
                      "the Settings action must exist")
        settingsAction.tap()
        let address = element(app, "settings.address")
        // 30 seconds, the same wait the accessibility test gives this navigation: on a loaded
        // hosted runner the toolbar push plus the renderer's first frame can outlast 10, and a
        // timeout here fails the size measurement before the screen has had its chance to draw.
        XCTAssertTrue(address.waitForExistence(timeout: 30),
                      "the settings screen must show its address field")
        XCTAssertGreaterThanOrEqual(address.frame.height, 44,
                                    "the settings address field must be at least 44 points tall")
        let save = element(app, "settings.save")
        XCTAssertTrue(save.waitForExistence(timeout: 10), "the settings screen must show its Save")
        XCTAssertGreaterThanOrEqual(save.frame.height, 44,
                                    "the settings Save must be at least 44 points tall")
        let picker = visibilityPicker(in: app)
        XCTAssertTrue(picker.waitForExistence(timeout: 10),
                      "the settings screen must show its target-language picker")
        XCTAssertGreaterThanOrEqual(picker.frame.height, 44,
                                    "the settings visibility picker must be at least 44 points tall")
        save.tap()
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 20),
                      "saving must return to the lookup screen")

        // The history screen: its scope picker is gone (GH-294), and the
        // screen opens on the device's own list — reached through the History
        // action, with the device list itself on screen.
        let historyAction = element(app, "history.action")
        XCTAssertTrue(historyAction.waitForExistence(timeout: 10),
                      "the History action must exist")
        historyAction.tap()
        XCTAssertTrue(element(app, "history.cached").waitForExistence(timeout: 10),
                      "the history screen must open on the device's own list")
        XCTAssertFalse(element(app, "history.scope").exists,
                       "the history screen must not carry a scope picker")
    }

    /// AC2: a device with nothing configured has no lookup to show and one action that leads to
    /// the screen where the backend is chosen.
    func testForcedClearedAddressShowsSettingsAction() {
        let app = launch(overridingSettingsWith: Self.clearedSettingsJSON)

        // The screen's own message first. The Settings action carries the same identifier on
        // the lookup screen's toolbar, so its existence alone cannot tell the two states apart,
        // and checking for the lookup screen before anything had been drawn would pass for the
        // wrong reason.
        XCTAssertTrue(wait(for: element(app, "unconfigured.message"), timeout: 30),
                      "an unconfigured install must show its no-backend message")
        XCTAssertTrue(element(app, "settings.action").exists,
                      "an unconfigured install must expose a Settings action")
        XCTAssertFalse(element(app, "lookup.input").exists,
                       "an unconfigured launch must not show the lookup screen")
    }

    /// The Settings screen as a user reaches it: opened from a configured app and prefilled with
    /// the address the app was given, refusing an address it cannot use without changing anything,
    /// retiring the backend when the field is cleared, and configuring the app again when a usable
    /// address is saved (AC3's and AC4's visible half, and AC9's "nothing else moved").
    func testSettingsValidatesAndSavingAnAddressConfiguresTheApp() {
        defer { restoreDebugSimulatorDefaults() }
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)

        let input = element(app, "settings.address")
        let settingsAction = element(app, "settings.action")
        let unconfigured = element(app, "unconfigured.message")
        let validation = element(app, "settings.validationMessage")
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "a launch whose settings name a backend must show the lookup screen")

        settingsAction.tap()
        XCTAssertTrue(wait(for: input), "no backend address field")
        XCTAssertEqual(input.value as? String, Self.loopbackAddress,
                       "the address field must show the address the app was given")
        let picker = visibilityPicker(in: app)
        XCTAssertTrue(picker.exists, "no target-language picker")
        for title in ["Both", "German", "English"] {
            XCTAssertTrue(picker.buttons[title].exists, "the picker has no \(title) segment")
        }
        let save = element(app, "settings.save")
        XCTAssertTrue(save.exists, "no Save action")

        // Clearing the field and saving retires the backend: the app goes to its unconfigured
        // state, which is where the Settings action lives again.
        enter(" ", in: input)
        save.tap()
        XCTAssertTrue(wait(for: unconfigured, timeout: 20),
                      "saving an empty address must retire the backend")
        XCTAssertFalse(input.exists, "the settings screen must have closed after a save")

        // A refused address says what is wrong, keeps the user on the screen, and leaves the app
        // unconfigured rather than half-configured (AC4).
        settingsAction.tap()
        XCTAssertTrue(wait(for: input), "Settings must reopen from the unconfigured state")
        enter("not-an-address", in: input)
        save.tap()
        XCTAssertTrue(wait(for: validation), "a refused address must show a validation message")
        XCTAssertTrue(save.exists, "a refused save must keep the user on the Settings screen")
        XCTAssertFalse(element(app, "lookup.input").exists,
                       "a refused save must not have configured a backend")

        // The accepted address gives the app a session again, and the language choice came from
        // the same screen (AC9 pins what a language-only change must not disturb). The picker is
        // queried again here rather than reused: the stack was discarded and rebuilt when the
        // backend went away and came back.
        let languagePicker = visibilityPicker(in: app)
        XCTAssertTrue(languagePicker.buttons["English"].exists, "no English segment after a save")
        languagePicker.buttons["English"].tap()
        enter(Self.loopbackAddress, in: input)
        save.tap()
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 20),
                      "saving a usable address must configure the app")
        XCTAssertFalse(validation.exists, "an accepted address must not keep a validation message")
    }

    // MARK: - The lookup surface (GH-67)

    /// The phrase the ticket's example flow types: valid, so a submission of it
    /// is a real lookup, and unmistakable, so a test can tell it apart from
    /// anything the app might have put in the field on its own.
    private static let examplePhrase = "делать из мухи слона"

    /// AC1: typing a valid phrase populates the field and starts nothing — no
    /// progress, no Cancel, no failure appears, because no lookup did.
    func testTypingDoesNotStartALookup() {
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)
        let input = element(app, "lookup.input")
        XCTAssertTrue(wait(for: input, timeout: 30), "the lookup screen must be on screen")

        enter(Self.examplePhrase, in: input)
        XCTAssertEqual(input.value as? String, Self.examplePhrase,
                       "typing must populate the input")

        // A moment for a lookup to have started and shown its first state, if
        // typing had started one: every active or finished lookup paints at
        // least one of progress, a failure or a completed card.
        XCTAssertFalse(wait(for: element(app, "lookup.progress"), timeout: 2),
                       "typing must not start a lookup")
        XCTAssertFalse(element(app, "lookup.cancel").exists,
                       "typing must not start a lookup")
        XCTAssertFalse(element(app, "failure.message").exists,
                       "typing must not start a lookup")
        XCTAssertEqual(input.value as? String, Self.examplePhrase,
                       "the typed phrase must still be in the field")
    }

    /// AC2: the system's own Paste fills the field from the clipboard and
    /// starts nothing — pasting is still only editing, and the app never reads
    /// the clipboard on its own.
    ///
    /// The clipboard is filled by the system's own Copy action on selected
    /// text, which is also the proof that nothing here is a programmatic
    /// clipboard read: this XCTest toolchain exposes no pasteboard API to set
    /// from the test process, and the app has no reason to need one.
    func testNativePasteFillsTheInputAndStartsNothing() {
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)
        let input = element(app, "lookup.input")
        XCTAssertTrue(wait(for: input, timeout: 30), "the lookup screen must be on screen")

        // Type the phrase, select it, and copy it with the edit menu's Copy.
        // Selecting text raises the system's edit menu on its own; a long
        // press is the fallback for a build that only raises it on request.
        enter(Self.examplePhrase, in: input)
        let copy = editMenuButton(named: "Copy", in: app, field: input)
        copy.tap()

        // Replace the field with something else, so a later Paste landing the
        // phrase can only have come from the clipboard.
        enter("x", in: input)
        XCTAssertEqual(input.value as? String, "x", "the field must hold the replacement")

        // Select the replacement and paste over it with the edit menu's Paste.
        let paste = editMenuButton(named: "Paste", in: app, field: input)
        paste.tap()
        XCTAssertEqual(input.value as? String, Self.examplePhrase,
                       "Paste must fill the input with the clipboard's contents")

        XCTAssertFalse(element(app, "lookup.progress").exists,
                       "Paste must not start a lookup")
        XCTAssertFalse(element(app, "lookup.cancel").exists,
                       "Paste must not start a lookup")
        XCTAssertFalse(element(app, "failure.message").exists,
                       "Paste must not start a lookup")
    }

    /// AC8's refused-input half and AC9: submitting input the admission rule
    /// rejects shows the validation message, offers no retry — the same text
    /// would only be refused again — and leaves the original input on screen.
    func testSubmittingInvalidInputShowsValidationAndKeepsTheInput() {
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)
        let input = element(app, "lookup.input")
        XCTAssertTrue(wait(for: input, timeout: 30), "the lookup screen must be on screen")

        enter("   ", in: input)
        let submit = element(app, "lookup.submit")
        XCTAssertTrue(submit.waitForExistence(timeout: 5), "the Look up button must be visible")
        submit.tap()

        let failure = element(app, "failure.message")
        XCTAssertTrue(wait(for: failure, timeout: 10),
                      "submitting blank text must show a validation message")
        // The message's own text, queried as the static text it is: the
        // identified element above proves the failure is *shown*, this proves
        // it says what to do.
        XCTAssertTrue(app.staticTexts["Type a phrase to look up."]
            .firstMatch.waitForExistence(timeout: 5),
            "the validation message must say what to do")
        XCTAssertFalse(element(app, "lookup.retry").exists,
                       "a refused phrase is not worth resending: no retry may be offered")

        // AC9: the failure changed the result area, not the input.
        XCTAssertTrue(element(app, "lookup.input").exists,
                      "the input must survive the failure")
        XCTAssertEqual(input.value as? String, "   ",
                       "the original input must remain available after failure")
    }

    /// AC3 and AC12: with the software keyboard open, the Look up button is
    /// still reachable, and the keyboard's own search key submits through the
    /// same path — a lookup starts, whichever of the two the user pressed.
    ///
    /// The assertion is deliberately about *a* lookup having started: progress,
    /// a completed card or a failure must appear after the key press, because
    /// whether the development backend answers is not this test's subject.
    func testKeyboardSearchKeyAndButtonSubmitThroughTheSamePath() {
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)
        let input = element(app, "lookup.input")
        XCTAssertTrue(wait(for: input, timeout: 30), "the lookup screen must be on screen")

        enter(Self.examplePhrase, in: input)

        // AC12: the field is focused, the keyboard is up, and the submit action
        // is still hittable — the layout keeps both reachable, not overlapped.
        XCTAssertTrue(input.exists, "the focused field must remain present")
        let submit = element(app, "lookup.submit")
        XCTAssertTrue(submit.isHittable,
                      "the Look up button must stay reachable with the keyboard open")

        // The keyboard's return key is the search key (submitLabel(.search)):
        // pressing it starts the lookup the same way the button does. Some
        // keyboard layouts still label that key "Return"; either label is the
        // field's submit key, and pressing it is the keyboard's half of AC3.
        let searchKey = app.keyboards.buttons["Search"].firstMatch
        let returnKey = app.keyboards.buttons["Return"].firstMatch
        var submitted = searchKey.waitForExistence(timeout: 5)
        let submitKey = submitted ? searchKey : returnKey
        submitted = submitted || returnKey.exists
        XCTAssertTrue(submitted,
                      "the open keyboard must show its search/return submit key")
        submitKey.tap()

        let started = element(app, "lookup.progress").waitForExistence(timeout: 10)
            || element(app, "lookup.complete").waitForExistence(timeout: 10)
            || element(app, "failure.message").waitForExistence(timeout: 10)
        XCTAssertTrue(started,
                      "the keyboard's search key must start the lookup like the button does")
    }

    /// AC4: during an active lookup the screen exposes Cancel, and pressing it
    /// ends the active display — the control is gone and the screen is idle
    /// again, input intact.
    ///
    /// The lookup is aimed at a hanging endpoint this test owns: it answers a
    /// health probe and then holds every other connection open, so the lookup
    /// stays active for as long as the test needs it to. A real backend would
    /// make the mid-flight window a matter of luck — a stored hit completes in
    /// about the time one element query takes — and a refused connection ends
    /// the lookup before Cancel could be pressed.
    func testCancelDuringAnActiveLookup() throws {
        let endpoint = HangingLookupEndpoint()
        try endpoint.start()
        defer { endpoint.stop() }

        let app = XCUIApplication()
        stopIfRunning(app)
        app.launchArguments = ["-\(Self.settingsKey)",
                               "{\"baseURL\":\"http://127.0.0.1:\(endpoint.port)\",\"targets\":\"both\"}"]
        app.launch()

        let input = element(app, "lookup.input")
        XCTAssertTrue(wait(for: input, timeout: 30), "the lookup screen must be on screen")

        enter(Self.examplePhrase, in: input)
        element(app, "lookup.submit").tap()

        let cancel = element(app, "lookup.cancel")
        XCTAssertTrue(cancel.waitForExistence(timeout: 10),
                      "an active lookup must expose Cancel")
        cancel.tap()

        XCTAssertFalse(cancel.waitForExistence(timeout: 5),
                       "cancelling must remove the Cancel control")
        XCTAssertTrue(element(app, "lookup.input").exists,
                      "cancelling must leave the screen usable")
        XCTAssertEqual(input.value as? String, Self.examplePhrase,
                       "cancelling must keep the typed phrase")
        app.terminate()
    }

    // MARK: - Interaction helpers

    /// Writes the Debug simulator default the plain launch expects: loopback and Both.
    ///
    /// Saving during a launch-argument override persists the chosen value, so the Settings
    /// walk would otherwise leave English (or a cleared address, if it failed mid-way) for
    /// the next process that starts with no arguments.
    private func restoreDebugSimulatorDefaults() {
        let app = XCUIApplication()
        stopIfRunning(app)
        app.launch()

        let settingsAction = element(app, "settings.action")
        XCTAssertTrue(wait(for: settingsAction, timeout: 30),
                      "restore needs the Settings action on whichever screen is showing")
        settingsAction.tap()

        let input = element(app, "settings.address")
        XCTAssertTrue(wait(for: input), "restore needs the backend address field")
        let picker = visibilityPicker(in: app)
        XCTAssertTrue(picker.buttons["Both"].exists, "restore needs the Both segment")
        picker.buttons["Both"].tap()
        enter(Self.loopbackAddress, in: input)
        element(app, "settings.save").tap()
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 20),
                      "restoring the Debug default must configure the loopback backend")
        app.terminate()
    }

    /// Launches with a settings value that is readable for this launch only.
    private func launch(overridingSettingsWith settingsJSON: String) -> XCUIApplication {
        let app = XCUIApplication()
        stopIfRunning(app)
        app.launchArguments = ["-\(Self.settingsKey)", settingsJSON]
        app.launch()
        return app
    }

    /// Terminates a process a previous test left behind, if any.
    ///
    /// Launch arguments apply to a launch, not to a running process, so attaching to a live app
    /// would keep that app's starting point instead of the one asked for here.
    private func stopIfRunning(_ app: XCUIApplication) {
        if app.state != .notRunning {
            app.terminate()
        }
    }

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func visibilityPicker(in app: XCUIApplication) -> XCUIElement {
        app.segmentedControls.matching(identifier: "settings.visibility").firstMatch
    }

    /// Waits for an element to exist, which is how a SwiftUI-rendered element becomes reliably
    /// queryable after a launch, a navigation, or a save.
    private func wait(for element: XCUIElement, timeout: TimeInterval = 10) -> Bool {
        element.waitForExistence(timeout: timeout)
    }

    /// A button of the system's edit menu over the field's current selection.
    ///
    /// Selecting text raises the edit menu on its own on current iOS; the long
    /// press is the fallback for a build that raises it only on request. The
    /// item is queried as any element whose label is its name: current iOS
    /// presents menu items with an automation type a typed `buttons` query
    /// excludes, while the label is what the item visibly carries.
    private func editMenuButton(named name: String, in app: XCUIApplication,
                                field: XCUIElement) -> XCUIElement {
        field.tap(withNumberOfTaps: 3, numberOfTouches: 1)
        if let item = menu(named: name, in: app, timeout: 3) { return item }
        field.press(forDuration: 0.4)
        guard let item = menu(named: name, in: app, timeout: 3) else {
            XCTFail("the edit menu must offer \(name)")
            return app.buttons[name].firstMatch
        }
        return item
    }

    /// Waits for any element labelled `name` to exist, or returns nil.
    private func menu(named name: String, in app: XCUIApplication,
                      timeout: TimeInterval) -> XCUIElement? {
        let predicate = NSPredicate(format: "label == %@", name)
        let item = app.descendants(matching: .any).matching(predicate).firstMatch
        return item.waitForExistence(timeout: timeout) ? item : nil
    }

    /// Replaces a text field's contents.
    ///
    /// Deletes what the field holds from its end, then types. Selecting it with a triple tap is
    /// not reliable: on iOS 27 the tap selects nothing in a URL field, the text is appended, and
    /// a typed space is trimmed away on save, so the old address stays. A single space is still a
    /// usable way to type "nothing": the save trims it and retires the backend.
    private func enter(_ text: String, in field: XCUIElement) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
        let held = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: held.count) + text)
    }
}

/// A loopback HTTP endpoint the test process owns, which answers a health
/// probe and then holds every other connection open without answering.
///
/// Aiming the app's lookup at it makes "a lookup is active" a state the test
/// controls instead of a window it hopes to hit: the client's request connects
/// and waits, so the screen stays in its submitting state for as long as the
/// test needs, and cancelling is the only way the lookup ends. The held
/// connections are simply never answered or closed; the process ends with the
/// test run and takes them with it.
private final class HangingLookupEndpoint: @unchecked Sendable {
    /// The port the endpoint listens on, assigned by the operating system.
    private(set) var port: UInt16 = 0

    private var listenFD: Int32 = -1
    private var thread: Thread?

    /// Begins listening on a free loopback port.
    func start() throws {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        precondition(fd >= 0, "the hanging endpoint needs a socket")
        var reuse: Int32 = 1
        _ = setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse,
                       socklen_t(MemoryLayout<Int32>.size))

        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = 0
        address.sin_addr.s_addr = UInt32(0x7f00_0001).bigEndian // 127.0.0.1
        let bound = withUnsafePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        precondition(bound == 0, "the hanging endpoint needs to bind a loopback port")
        precondition(listen(fd, 8) == 0, "the hanging endpoint needs to listen")

        var assigned = address
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        let named = withUnsafeMutablePointer(to: &assigned) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getsockname(fd, $0, &length)
            }
        }
        precondition(named == 0, "the hanging endpoint's port must be readable")
        port = UInt16(bigEndian: assigned.sin_port)

        listenFD = fd
        let loop = Thread { [self] in acceptLoop() }
        thread = loop
        loop.start()
    }

    /// Stops listening. Held connections go with the process.
    func stop() {
        if listenFD >= 0 {
            close(listenFD)
            listenFD = -1
        }
        thread = nil
    }

    private func acceptLoop() {
        while listenFD >= 0 {
            var clientAddress = sockaddr()
            var clientLength = socklen_t(MemoryLayout<sockaddr>.size)
            let client = withUnsafeMutablePointer(to: &clientAddress) { addressPointer in
                accept(listenFD, addressPointer, &clientLength)
            }
            if client < 0 { return }

            // One read is enough to see which request this is. The health probe
            // gets an answer; everything else — the lookup's POST — is held
            // open without a response, which is what keeps the client's lookup
            // running.
            var buffer = [UInt8](repeating: 0, count: 8192)
            let read = recv(client, &buffer, buffer.count, 0)
            if read > 0, let head = String(bytes: buffer[0..<read], encoding: .utf8),
               head.hasPrefix("GET /health") {
                let body = "{\"status\":\"ok\"}"
                let response = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: \(body.utf8.count)\r\n"
                    + "Connection: close\r\n\r\n\(body)"
                var mutableResponse = response
                mutableResponse.withUTF8 { bytes in
                    _ = send(client, bytes.baseAddress!, bytes.count, 0)
                }
                close(client)
            }
            // Otherwise: held. The connection is deliberately never answered.
        }
    }
}
