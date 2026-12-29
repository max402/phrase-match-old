import Foundation
import PhraseMatchCore
import SwiftUI
import Testing
import UIKit

@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - Fakes

/// A `LookupClient` whose stream the test drives frame by frame, the same seam
/// `LookupViewTests` uses: "a lookup is active" is a state the test controls.
private final class GatedLookupClient: LookupClient, @unchecked Sendable {
    private let lock = NSLock()
    private var continuations: [AsyncThrowingStream<ServerEvent, any Error>.Continuation] = []

    func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            self.lock.lock()
            self.continuations.append(continuation)
            self.lock.unlock()
        }
    }

    var streamCount: Int {
        lock.lock(); defer { lock.unlock() }
        return continuations.count
    }

    func yield(_ event: ServerEvent, toStream index: Int = 0) {
        continuation(at: index)?.yield(event)
    }

    private func continuation(
        at index: Int
    ) -> AsyncThrowingStream<ServerEvent, any Error>.Continuation? {
        lock.lock(); defer { lock.unlock() }
        guard continuations.indices.contains(index) else { return nil }
        return continuations[index]
    }
}

/// The store half of the seam: nothing cached, but the device-history rows the
/// test seeds, so the history screen has rows to name.
private final class TestCardStore: CardStore, @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [DeviceHistoryEntry] = []

    func seedDeviceHistory(_ rows: [DeviceHistoryEntry]) {
        lock.lock(); defer { lock.unlock() }
        entries = rows
    }

    func card(id: UUID) async throws -> CardEnvelope? { nil }

    func card(phrase: String) async throws -> CardEnvelope? { nil }

    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {}

    func upsert(_ card: CardEnvelope) async throws {}

    func deviceHistory() async throws -> [DeviceHistoryEntry] { seededEntries() }

    func mergeServerHistory(_ page: HistoryPage) async throws {}

    func serverHistory() async throws -> [HistoryItem] { [] }

    // The locking sits in a synchronous helper, because `NSLock` is unavailable
    // in asynchronous contexts.
    private func seededEntries() -> [DeviceHistoryEntry] {
        lock.lock(); defer { lock.unlock() }
        return entries
    }
}

/// The server half of the history seam: an empty page, and a card fetch that
/// nothing in these tests reaches.
private final class EmptyHistoryClient: HistoryClient, @unchecked Sendable {
    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        HistoryPage(items: [], nextBefore: nil)
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        throw PhraseMatchClientError.conflict(current: nil)
    }
}

/// The correction client that answers the open and refuses every save with a
/// conflict carrying the re-read card: the editor's conflict state is a state
/// the test drives, not a window it hopes to hit.
private final class ConflictingEditClient: CardEditClient, @unchecked Sendable {
    let opened: CardEnvelope
    let reRead: CardEnvelope

    init(opened: CardEnvelope, reRead: CardEnvelope) {
        self.opened = opened
        self.reRead = reRead
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        FetchedCard(card: opened, etag: "\"\(opened.revision)\"")
    }

    func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        throw PhraseMatchClientError.conflict(current: reRead)
    }
}

// MARK: - Fixtures

/// The seed fixture the presentation tests pin, decoded with the same wire
/// decoder the client uses — the fixture is the original bytes, not a copy.
private func tightenScrewsContent() throws -> CardContent {
    let resources = try #require(Bundle(for: FixtureToken.self).resourceURL)
    let data = try Data(contentsOf: resources.appending(path: "fixtures/seed/tighten-screws.json"))
    return try WireCoding.makeDecoder().decode(CardContent.self, from: data)
}

private func envelope(for content: CardContent, revision: Int,
                      meaning: String? = nil) -> CardEnvelope {
    var changed = content
    if let meaning {
        changed.meaning = meaning
    }
    return CardEnvelope(
        id: UUID(uuidString: "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")!,
        revision: revision,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
        provenance: CardProvenance(origin: .seed),
        content: changed)
}

private func previewEvent() -> PreviewEvent {
    PreviewEvent(meaning: "Eine vorläufige Bedeutung.",
                 language: "de",
                 variant: CardVariant(phrase: "Vorläufige Variante.",
                                      register: "neutral",
                                      closenessNote: "Vorläufig.",
                                      example: "Ein vorläufiger Satz."))
}

private func screenState(_ lookup: LookupState,
                         cachedCard: CardEnvelope? = nil,
                         failure: MobileFailure? = nil,
                         isRefreshing: Bool = false) -> LookupScreenState {
    LookupScreenState(lookup: lookup, cachedCard: cachedCard,
                      failure: failure, isRefreshing: isRefreshing)
}

private func completeEvent() -> CompleteEvent {
    CompleteEvent(card: envelope(for: try! tightenScrewsContent(), revision: 1),
                  servedFrom: .stored)
}

// MARK: - Reflection helpers

/// Every `String` reachable at any depth through the view's reflected body —
/// the same walk the view tests use.
private func collectedStrings(in view: some View) -> Set<String> {
    var result = Set<String>()
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        if let string = value as? String {
            result.insert(string)
            return
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

/// Every *explicit* accessibility label reachable through the view's reflected
/// body: the strings inside the label storages an `.accessibilityLabel`
/// attached, which is what a screen reader announces for the control it names.
///
/// SwiftUI stores the label two ways, and both are read here: a control that
/// is not itself text (a field, an indicator) carries the label in an
/// accessibility attachment's `AccessibilityLabelStorage`, while a `Text`
/// folds its label into its own storage as an `AccessibilityTextModifier`.
private func accessibleLabels(in view: some View) -> Set<String> {
    var result = Set<String>()
    var budget = 500_000
    func walkStrings(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        if let string = value as? String {
            result.insert(string)
            return
        }
        for child in Mirror(reflecting: value).children {
            walkStrings(child.value, depth: depth + 1)
        }
    }
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        let subject = String(describing: Mirror(reflecting: value).subjectType)
        if subject.contains("AccessibilityLabelStorage")
            || subject.contains("AccessibilityTextModifier") {
            walkStrings(value, depth: 0)
            return
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

/// Every accessibility trait set reachable through the view's reflected body,
/// described the way SwiftUI describes it — `"AccessibilityTraitSet(rawValue:
/// 2)"` for the header trait. The reference for what the header trait's
/// description *is* comes from a probe view carrying that trait alone, so the
/// assertion never hard-codes the raw value.
private func traitSignatures(in view: some View) -> Set<String> {
    var result = Set<String>()
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        if String(describing: Mirror(reflecting: value).subjectType)
            .contains("AccessibilityTraitSet") {
            result.insert(String(describing: value))
            return
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

/// A view carrying the header trait and nothing else, from which the header
/// trait's own signature is read.
private struct HeaderTraitProbe: View {
    var body: some View { Text("probe").accessibilityAddTraits(.isHeader) }
}

/// Every *non-nil* minimum width and height the view tree's flexible frames
/// carry — the hit-area floors GH-72 AC4 pins. Mirror boxes the frames'
/// optionals in a way `as? Double` will not see through, so the numbers are
/// read from their description, which for these frames is always `nil` or
/// `Optional(<number>)`.
private func minimumFrameSizes(in view: some View) -> [Double] {
    var result: [Double] = []
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        for child in Mirror(reflecting: value).children {
            if child.label == "minWidth" || child.label == "minHeight" {
                if let size = parseOptionalDouble(String(describing: child.value)) {
                    result.append(size)
                }
            }
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

private func parseOptionalDouble(_ description: String) -> Double? {
    guard description.hasPrefix("Optional("), description.hasSuffix(")") else { return nil }
    let inner = String(description.dropFirst("Optional(".count).dropLast())
    return inner == "nil" ? nil : Double(inner)
}

/// Whether any collected string holds `fragment`. Set membership is exact, and
/// the sentences the views show are longer than the fragments the tests name.
private func hasText(_ strings: Set<String>, _ fragment: String) -> Bool {
    strings.contains { $0.contains(fragment) }
}

/// Every value of type `T` reachable at any depth through reflection — a
/// nested custom view is opaque to its parent's describing output, so the
/// tests read the composition through the nodes it actually holds.
private func descendants<T>(ofType type: T.Type, in view: some View) -> [T] {
    var result: [T] = []
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200, result.count < 64 else { return }
        budget -= 1
        if let match = value as? T {
            result.append(match)
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

/// The describing output of a reflected view tree, with the escapes reflection
/// puts inside string literals resolved back.
private func rendered(_ view: some View) -> String {
    String(describing: view.body)
        .replacingOccurrences(of: "\\'", with: "'")
        .replacingOccurrences(of: "\\\"", with: "\"")
}

// MARK: - Async helpers

/// Run the main actor until `condition` holds, by yielding rather than
/// sleeping a fixed time — the pattern the coordinator tests use.
@MainActor
private func waitUntil(_ what: String, iterations: Int = 400,
                       _ condition: @MainActor @escaping () async throws -> Bool) async throws {
    for round in 0..<iterations {
        if try await condition() { return }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if try await condition() { return }
    Issue.record("timed out waiting for \(what)")
}

/// A unique, empty defaults suite and container for one `AppModel`.
@MainActor
private func makeStorageLocations(tag: String = UUID().uuidString) -> StorageLocations {
    let name = "AccessibilityBaselineTests.\(tag)"
    let defaults = UserDefaults(suiteName: name)!
    defaults.removePersistentDomain(forName: name)
    let container = FileManager.default.temporaryDirectory
        .appending(path: "AccessibilityBaselineTests-\(tag)", directoryHint: .isDirectory)
    return StorageLocations(defaults: defaults, containerURL: container,
                            isSharedAcrossProcesses: false)
}

/// One language's compiled strings table out of the host app's bundle, the
/// same reading the localization tests use.
private func compiledStrings(_ language: String) -> [String: String] {
    guard let lproj = Bundle.main.path(forResource: language, ofType: "lproj") else { return [:] }
    let url = URL(fileURLWithPath: lproj).appending(path: "Localizable.strings")
    return NSDictionary(contentsOfFile: url.path) as? [String: String] ?? [:]
}

// MARK: - The suite

/// The accessibility baseline (GH-72): every interactive control named, every
/// heading a header, the delivery states told apart by text, the 44 × 44 point
/// hit floor, the accessible text size, semantic system colours, and the
/// conflict comparison's separately labelled documents.
///
/// The views are checked through their built bodies — the same reflection the
/// existing view tests read: the strings a Mirror walk reaches, the explicit
/// accessibility labels and trait sets inside the attachment boxes, and the
/// minimum dimensions the flexible frames carry.
@MainActor
@Suite("AccessibilityBaseline")
struct AccessibilityBaselineTests {

    // MARK: - AC1: every interactive control has a localized accessible name

    /// The fields that would otherwise be unnamed carry their localized
    /// caption or placeholder as an explicit accessibility label, and every
    /// action's visible localized label *is* its accessible name.
    @Test("AC1 Every interactive control carries a localized accessible name")
    func everyInteractiveControlCarriesALocalizedAccessibleName() async throws {
        // The phrase field: named explicitly, in the device's language, by the
        // same localized placeholder it shows.
        let input = PhraseInputView(phrase: .constant("")) {}
        let inputLabels = accessibleLabels(in: input)
        #expect(inputLabels.contains("Russian phrase"),
                "the phrase field must carry its localized accessible name")
        let inputStrings = collectedStrings(in: input)
        #expect(inputStrings.contains("Look up"),
                "the submit action's visible localized label is its accessible name")

        // The settings address field: named explicitly, like the phrase field.
        let settings = SettingsView(model: AppModel(storage: makeStorageLocations()))
        #expect(accessibleLabels(in: settings).contains("https://backend.example.org"),
                "the address field must carry its localized accessible name")
        #expect(collectedStrings(in: settings).contains("Save"),
                "the Save action's visible localized label is its accessible name")

        // Every action control: the visible label is the name.
        let retry = collectedStrings(in: FailureView(failure: .timeout, onRetry: { }))
        #expect(retry.contains("Try again"), "the retry action must be named")
        #expect(retry.contains("The lookup ran out of time. Trying again may work."),
                "the failure must be explained in the device's language")

        // The editor's fields are each named by their caption: the correction
        // form's every text field carries an explicit accessibility label.
        // The fields the form composes directly are read out of the built
        // tree; the variant, warning and usage fields live inside `ForEach`
        // closures, which reflection cannot see, so their captions are pinned
        // in the source instead: every empty-title `TextField` in the form is
        // wrapped in a `labeledField` carrying its catalog caption.
        let content = try tightenScrewsContent()
        let editorCoordinator = CardEditorCoordinator(
            client: ConflictingEditClient(opened: envelope(for: content, revision: 1),
                                          reRead: envelope(for: content, revision: 2)),
            store: TestCardStore(),
            onSaved: { _ in })
        editorCoordinator.draft = content
        let editor = CardEditorView(coordinator: editorCoordinator, onClose: {})
        let editorLabels = accessibleLabels(in: editor)
        for caption in ["Meaning", "Origin note"] {
            #expect(editorLabels.contains(caption),
                    "the editor must name its \(caption) field")
        }
        let editorStrings = collectedStrings(in: editor)
        #expect(editorStrings.contains("Save"), "the editor's Save action must be named")
        #expect(editorStrings.contains("Close"), "the editor's Close action must be named")

        let editorSource = try String(
            contentsOf: URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent()
                .deletingLastPathComponent()
                .appendingPathComponent("PhraseMatch/Features/Editor/CardEditorView.swift"),
            encoding: .utf8)
        let textFieldCount = editorSource.components(separatedBy: "TextField(\"\",")
            .count - 1
        let labeledFieldCount = editorSource.components(separatedBy: "labeledField(")
            .count - 1
        // The definition reads `labeledField<Content: View>(`, so every
        // `labeledField(` occurrence in the source is a call site wrapping a
        // field.
        #expect(textFieldCount > 0, "the correction form must have fields")
        #expect(textFieldCount == labeledFieldCount,
                "every empty-title TextField must sit under a labeledField caption")
        for key in ["editor.field.phrase", "editor.field.register",
                    "editor.field.closeness", "editor.field.example",
                    "editor.field.note", "editor.origin.note",
                    "editor.usage.index"] {
            #expect(editorSource.contains("\"\(key)"),
                    "the editor must caption its field with the catalog key \(key)")
        }

        // The Share extension's controls. The submit control is the app's own
        // `PhraseInputView` composed into the sheet — a nested custom view is
        // opaque to its parent's reflection, so the input is read out of the
        // node the sheet actually holds.
        let share = ShareLookupView(initialPhrase: "тест",
                                    coordinator: LookupCoordinator(
                                        client: GatedLookupClient(), store: TestCardStore()),
                                    targets: .both,
                                    onDone: {}, onCancel: {})
        let shareStrings = collectedStrings(in: share)
        #expect(shareStrings.contains("Cancel"), "the sheet's Cancel must be named")
        #expect(shareStrings.contains("Done"), "the sheet's Done must be named")
        let shareInputs = descendants(ofType: PhraseInputView.self, in: share)
        #expect(!shareInputs.isEmpty, "the sheet must compose the app's phrase input")
        #expect(shareInputs.contains { collectedStrings(in: $0).contains("Look up") },
                "the sheet's submit must be named")

        let problem = ShareProblemView(problem: .backendUnavailable, onDone: {})
        #expect(collectedStrings(in: problem).contains("Done"),
                "the problem screen's Done must be named")

        // A history row is a button whose accessible name is its visible
        // content: the phrase and the lookup time.
        let store = TestCardStore()
        store.seedDeviceHistory([
            DeviceHistoryEntry(id: UUID(uuidString: "BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")!,
                               cardID: UUID(uuidString: "CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")!,
                               phrase: "затянуть гайки",
                               completedAt: Date(timeIntervalSince1970: 1_700_000_000), outcome: "completed"),
        ])
        let historyCoordinator = HistoryCoordinator(client: EmptyHistoryClient(), store: store)
        historyCoordinator.refresh(scope: .device)
        try await waitUntil("the history rows to load") {
            !historyCoordinator.deviceRows.isEmpty
        }
        let historyStrings = collectedStrings(
            in: HistoryView(coordinator: historyCoordinator, targets: .both, onEdit: { _ in }))
        #expect(historyStrings.contains("затянуть гайки"),
                "the history row's accessible name must be the phrase it shows")
        // The scope picker is gone (GH-294): the screen shows the device's own
        // list, whose caption says the rows are this device's saved copy.
        #expect(historyStrings.contains("Saved on this device"),
                "the device list must carry its saved-on-device caption")
        #expect(!historyStrings.contains("History scope"),
                "the history screen must no longer carry the scope picker's label")

        // The row itself is a button built inside a `ForEach` closure —
        // invisible to reflection — so its identity and its full-area hit
        // shape are pinned in the source: the row keeps the identifier and
        // makes its whole visible content tappable.
        let historySource = try String(
            contentsOf: URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent()
                .deletingLastPathComponent()
                .appendingPathComponent("PhraseMatch/Features/History/HistoryView.swift"),
            encoding: .utf8)
        #expect(historySource.contains(".accessibilityIdentifier(\"history.row.\\(id)\")"),
                "the history row must keep its identity")
        #expect(historySource.contains(".contentShape(Rectangle())"),
                "the history row's whole content must be tappable")
    }

    /// The status indicators are named, not just drawn: where no visible text
    /// repeats the state, the indicator itself carries a localized accessible
    /// label; where an adjacent Text already says it, the indicator is hidden
    /// from VoiceOver so the state is announced once, through that text.
    @Test("AC1 Progress indicators are named, not just drawn")
    func progressIndicatorsAreNamed() {
        let previewLabels = accessibleLabels(in: PreviewCardView(preview: previewEvent(),
                                                                 targets: .both))
        #expect(previewLabels.contains("Looking up…"),
                "the preview's progress indicator must be named")

        // The submitting state's visible progress text is what VoiceOver
        // announces; the spinner beside it is hidden, not labelled, so the
        // wording is never read twice.
        let submittingStrings = collectedStrings(in: LookupResultView(
            state: screenState(.submitting), targets: .both,
            onRetry: nil, onEdit: nil))
        #expect(submittingStrings.contains("Looking up…"),
                "the submitting state must show its progress text")
    }

    // MARK: - AC2: headings and ranks read in logical order

    /// The target section's language heading carries the header trait, and a
    /// variant is announced with its language, its one-based rank and its
    /// phrase together — the ticket's pinned example.
    @Test("AC2 Target headings are headers and variants announce language, rank and phrase")
    func targetHeadingsAndVariantAnnouncements() throws {
        let content = try tightenScrewsContent()
        let german = try #require(content.targets.first { $0.language == "de" })
        let firstVariant = try #require(german.variants.first)

        // The header trait's own signature, read from a probe carrying that
        // trait alone — never hard-coded.
        let headerSignature = try #require(traitSignatures(in: HeaderTraitProbe()).first)

        let section = TargetSectionView(target: german)
        let sectionTraits = traitSignatures(in: section)
        #expect(sectionTraits.contains(headerSignature),
                "the language heading must carry the header trait")

        // The ticket's pinned announcement: visible rank 1 and phrase
        // "die Daumenschrauben anziehen" are announced as
        // "German, variant 1, die Daumenschrauben anziehen".
        let variant = VariantView(variant: firstVariant, rank: 1, language: german.language)
        #expect(accessibleLabels(in: variant)
                    .contains("German, variant 1, \(firstVariant.phrase)"),
                "the variant must announce its language, one-based rank and phrase together")
        // The visible line is unchanged, and the explicit label replaces the
        // line's own announcement, so the rank is never announced twice.
        #expect(rendered(variant).contains("1. \(firstVariant.phrase)"))

        // The preview's language heading is a header too, and its variant
        // carries the same combined announcement. The preview's variant is a
        // nested view — opaque to the preview's own reflection — so the
        // announcement is read out of the node the preview holds.
        let preview = PreviewCardView(preview: previewEvent(), targets: .both)
        #expect(traitSignatures(in: preview).contains(headerSignature),
                "the preview's language heading must carry the header trait")
        let previewVariants = descendants(ofType: VariantView.self, in: preview)
        #expect(!previewVariants.isEmpty, "the preview must carry its variant")
        #expect(previewVariants.contains {
            accessibleLabels(in: $0)
                .contains("German, variant 1, \($0.variant.phrase)")
        }, "the preview's variant must announce language, rank and phrase")
    }

    /// The card reads in its document order — source, meaning, the named
    /// target sections with their ranked variants, the warnings, the usage
    /// notes, and the origin — in the rendered trees themselves.
    ///
    /// The order is read at the two seams the card is built from: the card's
    /// own tree (source, meaning, the target sections' data, usage, origin —
    /// a target section is a nested view inside a `ForEach` closure, so the
    /// section's internal order is read from the section's own tree).
    @Test("AC2 The card reads from source to meaning to variants, warnings, usage and origin")
    func cardReadsInDocumentOrder() throws {
        let content = try tightenScrewsContent()
        let cardDump = String(describing: CardDetailView(card: envelope(for: content, revision: 1),
                                                         targets: .both).cardContent)
            .replacingOccurrences(of: "\\'", with: "'")

        func index(_ dump: String, _ needle: String) -> String.Index? {
            dump.range(of: needle)?.lowerBound
        }

        // The card's own reading order: source, meaning, the target sections
        // (their data — the sections' headings and rank lines are the
        // sections' own, checked below), the usage notes, the origin.
        let german = try #require(content.targets.first { $0.language == "de" })
        let source = try #require(index(cardDump, content.source.phrase))
        let meaning = try #require(index(cardDump, content.meaning))
        let firstGermanVariant =
            try #require(index(cardDump, german.variants[0].phrase))
        let usageHeading =
            try #require(index(cardDump, LocalizedStringResource("card.usageNotes").resolved))
        let originLabel =
            try #require(index(cardDump,
                               CardPresentation.localizedOriginLabel(content.origin.status)))

        #expect(source < meaning, "the source must precede the meaning")
        #expect(meaning < firstGermanVariant,
                "the meaning must precede the target sections' variants")
        #expect(firstGermanVariant < usageHeading,
                "the target sections must precede the usage notes")
        #expect(usageHeading < originLabel, "the usage notes must precede the origin")

        // The section's own reading order: the named language heading, then
        // the ranked variants in rank order, then the phrases to avoid. The
        // rank lines themselves are the variants' own (pinned by the
        // presentation tests); the section's tree carries the heading, the
        // ranked variant data in order, and the warnings heading.
        let sectionDump = String(describing: TargetSectionView(target: german).body)
            .replacingOccurrences(of: "\\'", with: "'")
        let heading = try #require(index(sectionDump,
                                         CardPresentation.localizedLanguageName("de")))
        let rank1 = try #require(index(sectionDump, german.variants[0].phrase))
        let rank2 = try #require(index(sectionDump, german.variants[1].phrase))
        let rank3 = try #require(index(sectionDump, german.variants[2].phrase))
        let avoid = try #require(index(sectionDump,
                                       LocalizedStringResource("card.avoid").resolved))

        #expect(heading < rank1, "the named language must precede its ranked variants")
        #expect(rank1 < rank2, "the ranks must read in order")
        #expect(rank2 < rank3, "the ranks must read in order")
        #expect(rank3 < avoid, "the variants must precede the warnings")
    }

    /// The combined announcement is the catalog's in both languages: the
    /// English wording is the ticket's, the Russian wording is the same
    /// composition localized.
    @Test("AC2 The variant announcement is owned by the catalog in both languages")
    func variantAnnouncementIsCatalogOwned() throws {
        let english = compiledStrings("en")["variant.announced %@ %lld %@"]
        let russian = compiledStrings("ru")["variant.announced %@ %lld %@"]
        #expect(english == "%1$@, variant %2$lld, %3$@",
                "the English announcement wording drifted: \(english ?? "nil")")
        #expect(russian == "%1$@, вариант %2$lld, %3$@",
                "the Russian announcement wording drifted: \(russian ?? "nil")")

        // The runtime composition, in English, is the ticket's example. The
        // language, the rank and the phrase all travel as interpolated
        // arguments, exactly the way `VariantView` composes them.
        let phrase = "die Daumenschrauben anziehen"
        #expect(String(localized: LocalizedStringResource(
            "variant.announced \(CardPresentation.localizedLanguageName("de")) \(1) \(phrase)",
            locale: Locale(identifier: "en")))
            == "German, variant 1, die Daumenschrauben anziehen")
    }

    // MARK: - AC3: the states are distinguishable without colour

    /// Every delivery state says what it is in text: progress, a provisional
    /// result, an offline failure and a terminal failure each carry their own
    /// wording, and no state's wording appears in another's.
    @Test("AC3 Loading, provisional, offline and failure states are told apart by text")
    func deliveryStatesAreDistinguishableByText() {
        let submitting = collectedStrings(in: LookupResultView(
            state: screenState(.submitting), targets: .both,
            onRetry: nil, onEdit: nil))
        #expect(submitting.contains("Looking up…"), "progress must say so in text")
        #expect(submitting.contains("lookup.progress"),
                "the submitting state must be identifiable as such")
        #expect(!submitting.contains("Preliminary result"))
        #expect(!submitting.contains("No network connection"))

        let provisional = collectedStrings(in: LookupResultView(
            state: screenState(.provisional(previewEvent())), targets: .both,
            onRetry: nil, onEdit: nil))
        #expect(provisional.contains("lookup.preview"),
                "the provisional state must be identifiable as such")
        #expect(!provisional.contains("lookup.progress"),
                "the provisional state is not the submitting state")
        // The preview card is the app's shared view composed into the result
        // surface — a nested custom view is opaque to its parent's reflection —
        // so its own wording is read out of the preview node directly.
        #expect(collectedStrings(in: PreviewCardView(preview: previewEvent(),
                                                     targets: .both))
                    .contains("Preliminary result"),
                "provisional content must be labelled as such")

        let offline = collectedStrings(in: FailureView(failure: .offline, onRetry: nil))
        #expect(offline.contains("No network connection"),
                "the offline state must say so in text")

        let failed = collectedStrings(in: FailureView(failure: .timeout, onRetry: { }))
        #expect(failed.contains("The lookup ran out of time. Trying again may work."),
                "a failure must say what happened")
        #expect(!failed.contains("No network connection"),
                "a timeout is not the offline state")

        // Every state's wording is distinct from every other's.
        let wordings = ["Looking up…", "Preliminary result", "No network connection",
                        "The lookup ran out of time. Trying again may work."]
        #expect(Set(wordings).count == wordings.count,
                "the states must not share one wording")
    }

    /// The conflict state is told apart by text as well: the banner names the
    /// situation, the comparison names both documents, and neither the saved
    /// confirmation nor the failure wording stands in for them.
    @Test("AC3 The conflict state is distinguishable by text")
    func conflictStateIsDistinguishableByText() async throws {
        let content = try tightenScrewsContent()
        let opened = envelope(for: content, revision: 1)
        let reRead = envelope(for: content, revision: 2, meaning: "Eine andere Bedeutung.")
        let coordinator = CardEditorCoordinator(
            client: ConflictingEditClient(opened: opened, reRead: reRead),
            store: TestCardStore(),
            onSaved: { _ in })
        coordinator.open(cardID: opened.id)
        try await waitUntil("the editor to open") {
            coordinator.state.phase == .editing
        }
        coordinator.save()
        try await waitUntil("the save to conflict") {
            coordinator.state.phase == .conflict
        }

        let editor = CardEditorView(coordinator: coordinator, onClose: {})
        let strings = collectedStrings(in: editor)
        #expect(strings.contains("This card has changed"),
                "the conflict banner must name the situation in text")
        #expect(hasText(strings, "The card is now at revision 2."),
                "the conflict must say which revision the card stands at")
        #expect(!hasText(strings, "Saved — revision"),
                "a conflict is not the saved state")

        // The comparison itself is the shared `ConflictReviewView` composed
        // into the editor — a nested view, opaque to the editor's own
        // reflection — so it is read out of the node the editor holds: the
        // retained draft beside the re-read card, at the revision the banner
        // names. Its own headings and separate labelling are pinned by the
        // comparison's own test below.
        let reviews = descendants(ofType: ConflictReviewView.self, in: editor)
        #expect(!reviews.isEmpty, "the conflict must put the comparison on review")
        let review = try #require(reviews.first)
        #expect(review.draft == coordinator.draft,
                "the comparison must carry the retained draft")
        #expect(review.current.revision == 2,
                "the comparison must carry the re-read card the banner names")
        #expect(coordinator.state.persistedForReview?.revision == 2,
                "the editor must hold the re-read card for review")
    }

    // MARK: - AC4: the 44 × 44 point hit floor

    /// Every interactive control's minimum frame is at least 44 × 44 points:
    /// no constructed screen carries a minimum dimension below the floor, and
    /// every custom control the screens own carries the floor itself.
    @Test("AC4 Every interactive hit area is at least 44 × 44 points")
    func interactiveHitAreasAreAtLeastFortyFourPoints() async throws {
        // The lookup screen while a lookup is active: the submit, cancel and
        // (on completion) the editor action all carry the floor.
        let client = GatedLookupClient()
        let coordinator = LookupCoordinator(client: client, store: TestCardStore())
        coordinator.submit(phrase: "затянуть гайки")
        try await waitUntil("the lookup to start") { client.streamCount > 0 }
        let activeSizes = minimumFrameSizes(in: LookupView(coordinator: coordinator,
                                                           targets: .both, onEdit: { _ in }))
        #expect(!activeSizes.isEmpty, "the active screen must carry hit-area floors")
        #expect(activeSizes.allSatisfy { $0 >= 44 },
                "no minimum dimension may fall below 44 points: \(activeSizes)")
        #expect(activeSizes.contains(44), "the custom controls must carry the floor")

        // The failure screen with its retry.
        let failureSizes = minimumFrameSizes(
            in: FailureView(failure: .timeout, onRetry: { }))
        #expect(failureSizes.allSatisfy { $0 >= 44 })
        #expect(failureSizes.contains(44), "the retry must carry the floor")

        // The completed card's editor action.
        let completedSizes = minimumFrameSizes(in: LookupResultView(
            state: screenState(.complete(completeEvent())), targets: .both,
            onRetry: nil, onEdit: { _ in }))
        #expect(completedSizes.allSatisfy { $0 >= 44 })
        #expect(completedSizes.contains(44), "the editor action must carry the floor")

        // The Share extension's screens.
        let shareSizes = minimumFrameSizes(in: ShareLookupView(
            initialPhrase: "тест",
            coordinator: LookupCoordinator(client: GatedLookupClient(),
                                            store: TestCardStore()),
            targets: .both, onDone: {}, onCancel: {}))
        #expect(shareSizes.allSatisfy { $0 >= 44 })
        #expect(shareSizes.contains(44), "the sheet's controls must carry the floor")

        let problemSizes = minimumFrameSizes(
            in: ShareProblemView(problem: .backendUnavailable, onDone: {}))
        #expect(problemSizes.allSatisfy { $0 >= 44 })
        #expect(problemSizes.contains(44), "the problem screen's Done must carry the floor")

        // The settings form: the Save button and the segmented picker.
        let settingsSizes = minimumFrameSizes(
            in: SettingsView(model: AppModel(storage: makeStorageLocations())))
        #expect(settingsSizes.allSatisfy { $0 >= 44 },
                "no minimum dimension may fall below 44 points: \(settingsSizes)")
        #expect(settingsSizes.contains(44), "the settings controls must carry the floor")

        // The editor's chrome and footer.
        let content = try tightenScrewsContent()
        let editorCoordinator = CardEditorCoordinator(
            client: ConflictingEditClient(opened: envelope(for: content, revision: 1),
                                          reRead: envelope(for: content, revision: 2)),
            store: TestCardStore(),
            onSaved: { _ in })
        editorCoordinator.draft = content
        let editorSizes = minimumFrameSizes(in: CardEditorView(coordinator: editorCoordinator,
                                                               onClose: {}))
        #expect(editorSizes.allSatisfy { $0 >= 44 },
                "no minimum dimension may fall below 44 points: \(editorSizes)")
        #expect(editorSizes.contains(44), "the editor's controls must carry the floor")

        // The history screen: its rows are buttons built inside `ForEach`
        // closures — invisible to reflection, the way the row's identity is
        // in the AC1 test. The screen's hit floor is therefore pinned in the
        // source: the row label carries the 44 pt frame and its content shape
        // inside the Button, and the screen opens through `open(signedIn:)`,
        // which the source pins too.
        // Whatever the built tree does reflect must not fall below 44 either.
        let store = TestCardStore()
        store.seedDeviceHistory([
            DeviceHistoryEntry(id: UUID(uuidString: "BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")!,
                               cardID: UUID(uuidString: "CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")!,
                               phrase: "затянуть гайки",
                               completedAt: Date(timeIntervalSince1970: 1_700_000_000), outcome: "completed"),
        ])
        let historyCoordinator = HistoryCoordinator(client: EmptyHistoryClient(), store: store)
        historyCoordinator.refresh(scope: .device)
        try await waitUntil("the history rows to load") {
            !historyCoordinator.deviceRows.isEmpty
        }
        let historySizes = minimumFrameSizes(in: HistoryView(coordinator: historyCoordinator,
                                                             targets: .both,
                                                             onEdit: { _ in }))
        #expect(historySizes.allSatisfy { $0 >= 44 },
                "no minimum dimension may fall below 44 points: \(historySizes)")

        let historySource = try String(
            contentsOf: URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent()
                .deletingLastPathComponent()
                .appendingPathComponent("PhraseMatch/Features/History/HistoryView.swift"),
            encoding: .utf8)
        #expect(historySource.contains(
                ".frame(minWidth: 44, maxWidth: .infinity, minHeight: 44, alignment: .leading)\n"
                    + "            .contentShape(Rectangle())"),
                "the history row's hit area must be the frame inside its button label")
        #expect(historySource.contains("coordinator.open(signedIn: isSignedIn())"),
                "the history screen must open through the signed-in flag")
        #expect(!historySource.contains("scopeBinding"),
                "the scope picker's binding must be gone with the picker")
    }

    /// The controls a SwiftUI frame cannot grow take their height from the app,
    /// so it does not depend on the iOS version: each is at least 44 points
    /// tall when laid out. The settings and history screens use these, and the
    /// editor's fields and origin menu carry their own floor.
    @Test("AC4 Segmented controls, the address field and the editor controls meet the floor")
    func systemControlsAreSizedToTheHitFloor() throws {
        let proposed = CGSize(width: 320, height: 480)
        let segmented = UIHostingController(rootView: TallSegmentedControl(
            label: "scope", identifier: "scope",
            segments: [.init(value: 0, title: "First"), .init(value: 1, title: "Second")],
            selection: .constant(0)))
        #expect(segmented.sizeThatFits(in: proposed).height >= 44)

        let field = UIHostingController(rootView: AddressTextField(
            placeholder: "address", identifier: "address", text: .constant("")))
        #expect(field.sizeThatFits(in: proposed).height >= 44)

        let editorSource = try String(
            contentsOf: URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent()
                .deletingLastPathComponent()
                .appendingPathComponent("PhraseMatch/Features/Editor/CardEditorView.swift"),
            encoding: .utf8)
        #expect(editorSource.contains(".modifier(TapToFocus())"),
                "every editor field must focus from its whole hit area")
        #expect(editorSource.contains(
                ".frame(minWidth: 44, minHeight: 44)\n"
                    + "                .contentShape(Rectangle())\n"
                    + "            }\n"
                    + "            .accessibilityLabel(statusName)"),
                "the origin menu's label must carry the hit floor")
    }

    // MARK: - AC5: the accessible text size

    /// At the largest accessibility text size the whole lookup screen still
    /// builds and renders, and the surfaces that hold unbounded content are
    /// scrollable: the result surface and the correction form scroll, the
    /// settings are a form.
    @Test("AC5 The largest accessibility text size scrolls to every field and action")
    func accessibleTextSizesKeepEverythingReachable() throws {
        // The composed lookup screen renders offscreen at the largest text
        // size instead of clipping.
        let screen = LookupView(coordinator: LookupCoordinator(client: GatedLookupClient(),
                                                               store: TestCardStore()),
                                targets: .both, onEdit: { _ in })
            .environment(\.dynamicTypeSize, .accessibility5)
            .frame(width: 320)
        let renderer = ImageRenderer(content: screen)
        renderer.scale = 1
        #expect(renderer.cgImage != nil, "the lookup screen must render at the largest size")
        #expect((renderer.cgImage?.height ?? 0) > 0)

        // The result surface scrolls, so content past the screen height stays
        // reachable; so does the correction form.
        #expect(rendered(LookupResultView(state: screenState(.idle, cachedCard: envelope(
            for: try tightenScrewsContent(), revision: 1)), targets: .both,
            onRetry: nil, onEdit: nil)).contains("ScrollView"),
                "the result surface must scroll")

        let content = try tightenScrewsContent()
        let editorCoordinator = CardEditorCoordinator(
            client: ConflictingEditClient(opened: envelope(for: content, revision: 1),
                                          reRead: envelope(for: content, revision: 2)),
            store: TestCardStore(),
            onSaved: { _ in })
        editorCoordinator.draft = content
        #expect(rendered(CardEditorView(coordinator: editorCoordinator, onClose: {}))
                    .contains("ScrollView"),
                "the correction form must scroll")

        // The settings form renders at the largest size too. A form proposes
        // its own height, so the offscreen render gives it a bounded frame.
        let settingsRenderer = ImageRenderer(
            content: SettingsView(model: AppModel(storage: makeStorageLocations()))
                .environment(\.dynamicTypeSize, .accessibility5)
                .frame(width: 320, height: 1600))
        settingsRenderer.scale = 1
        #expect(settingsRenderer.cgImage != nil,
                "the settings form must render at the largest size")
    }

    // MARK: - AC6: semantic system colours

    /// The listed views paint with semantic system colours only — no literal
    /// RGB, no colour asset, no fixed foreground colour — so light appearance,
    /// dark appearance and increased contrast all inherit readable pairings
    /// from the system.
    @Test("AC6 Light and dark appearances keep readable text and controls")
    func semanticSystemColoursOnly() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()  // ios/PhraseMatchTests
            .deletingLastPathComponent()  // ios
        let files = [
            "Shared/Views/CardDetailView.swift",
            "Shared/Views/TargetSectionView.swift",
            "Shared/Views/VariantView.swift",
            "Shared/Views/PreviewCardView.swift",
            "Shared/Views/PhraseInputView.swift",
            "Shared/Views/LookupResultView.swift",
            "Shared/Views/FailureView.swift",
            "PhraseMatch/Features/Lookup/LookupView.swift",
            "PhraseMatch/Features/History/HistoryView.swift",
            "PhraseMatch/Features/History/HistoryCardView.swift",
            "PhraseMatch/Features/Editor/CardEditorView.swift",
            "PhraseMatch/Features/Editor/ConflictReviewView.swift",
            "PhraseMatch/Features/Settings/SettingsView.swift",
            "PhraseMatchShare/ShareLookupView.swift",
        ]
        let forbidden = ["Color(red", "Color(.sRGB", "Color(hue", "Color.white",
                         "Color.black", "#colorLiteral", ".foregroundColor("]
        for file in files {
            let source = try String(contentsOf: root.appendingPathComponent(file),
                                    encoding: .utf8)
            for pattern in forbidden {
                #expect(!source.contains(pattern),
                        "\(file): \(pattern) is not a semantic system colour")
            }
        }

        // The semantic pairings the views do use are the system's own.
        let failureSource = try String(
            contentsOf: root.appendingPathComponent("Shared/Views/FailureView.swift"),
            encoding: .utf8)
        #expect(failureSource.contains(".foregroundStyle(.red)"),
                "the failure wording must use the system's semantic colour")
    }

    // MARK: - AC7: the conflict comparison labels both documents

    /// The conflict comparison identifies the draft and the persisted values
    /// separately: two header-trait headings, two sets of identifiers, and
    /// each document's own values under its own heading.
    @Test("AC7 Conflict review identifies draft and persisted values separately")
    func conflictReviewLabelsDraftAndPersistedSeparately() throws {
        let content = try tightenScrewsContent()
        let draft = content
        let persisted = envelope(for: content, revision: 2,
                                 meaning: "Eine vollständig andere Bedeutung.")

        let review = ConflictReviewView(draft: draft, current: persisted,
                                        structureMatches: false)
        let strings = collectedStrings(in: review)
        #expect(strings.contains("review.draft.heading"),
                "the draft section must be identified")
        #expect(strings.contains("review.persisted.heading"),
                "the persisted section must be identified")
        #expect(strings.contains("review.draft.meaning"),
                "the draft's meaning must be identified as the draft's")
        #expect(strings.contains("review.persisted.meaning"),
                "the persisted meaning must be identified as the persisted card's")
        #expect(strings.contains("Your draft — kept as edited"),
                "the draft heading must say what the document is")
        #expect(strings.contains("Current saved values (revision 2) — read-only"),
                "the persisted heading must name the revision it compares against")

        // Both documents' own values are present and labelled separately:
        // each meaning shows behind its own "Meaning:" label, and the two
        // documents carry different values.
        #expect(hasText(strings, "Meaning: \(draft.meaning)"),
                "the draft's meaning must show behind its own label")
        #expect(hasText(strings, "Meaning: \(persisted.content.meaning)"),
                "the persisted card's meaning must show behind its own label")

        // Both headings carry the header trait, so a screen reader can move
        // between the two documents.
        let headerSignature = try #require(traitSignatures(in: HeaderTraitProbe()).first)
        let reviewTraits = traitSignatures(in: review)
        #expect(reviewTraits.contains(headerSignature),
                "the comparison's section headings must carry the header trait")

        // A diverged structure is named as the reason Save is blocked.
        #expect(hasText(strings, "Save is blocked"),
                "the structure mismatch must explain why Save is blocked")
    }
}

/// Resolves the bundle the runner loads these tests from, so the fixture
/// lookup never falls back to the host app's bundle.
private final class FixtureToken: NSObject {}