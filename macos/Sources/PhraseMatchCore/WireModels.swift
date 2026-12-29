import Foundation

/// Typed models for the PhraseMatch HTTP and SSE contract.
///
/// The wire format is defined in `docs/plan/poc-plan.md` §3–§4 and the shared
/// fixtures in `contract/fixtures/wire/`. Field names are camelCase and match
/// the contract exactly, so `Codable` synthesis needs no key mapping.
///
/// Conventions from the contract and the T-003 architect notes:
/// - Card IDs are UUID strings; history IDs and cursors stay decimal strings
///   so bigint precision survives (values above 2^53 must not round-trip
///   through a floating-point type).
/// - UTC timestamps are accepted with whole and fractional seconds.
/// - Provenance is `{origin:"seed"}` or `{origin:"generated", provider,
///   model, promptVersion}`.

/// RFC 3339 UTC timestamp handling in the canonical contract form
/// (T-011b, plan §4 coordinator note): an uppercase `T`, a literal
/// uppercase `Z`, and an optional fractional second of 1–9 digits —
/// whole seconds included. Numeric offsets (even `+00:00`), lowercase
/// `t`/`z`, and a 10-or-more-digit fraction are rejected. Encoding always
/// emits fractional seconds.
public enum WireDate {
    // ISO8601DateFormatter is not marked Sendable, but once configured at
    // init it is only read afterwards, and Foundation documents formatters
    // as thread-safe when not mutated.
    private nonisolated(unsafe) static let fractionalFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter
    }()

    /// The most fractional digits the canonical form allows: nanosecond
    /// precision. A longer fraction is a non-canonical form and is rejected.
    static let maxFractionDigits = 9

    /// Parse a canonical UTC timestamp: `YYYY-MM-DDTHH:MM:SS` with an
    /// optional `.` and 1–9 fractional digits, terminated by a literal
    /// uppercase `Z`. Everything else — numeric offsets, lowercase `t`/`z`,
    /// missing zone, a 10-digit fraction — returns nil. Calendar validity
    /// (month 1–12, a day that exists in the month, hour ≤ 23,
    /// minute/second ≤ 59) is checked here rather than by the calendar,
    /// which would silently normalize out-of-range components. The
    /// resolved instant uses proleptic Gregorian day counting, so dates
    /// before the 1582 calendar cutover are not shifted.
    public static func parse(_ text: String) -> Date? {
        let bytes = Array(text.utf8)
        // The shortest canonical timestamp is 20 bytes and must end in `Z`.
        guard bytes.count >= 20, bytes.last == UInt8(ascii: "Z") else { return nil }

        // Fixed skeleton: 4 digits - 2 - 2 - 'T' - 2 : 2 : 2.
        guard bytes[4] == UInt8(ascii: "-"),
              bytes[7] == UInt8(ascii: "-"),
              bytes[10] == UInt8(ascii: "T"),
              bytes[13] == UInt8(ascii: ":"),
              bytes[16] == UInt8(ascii: ":") else { return nil }

        guard let year = number(bytes, 0..<4),
              let month = number(bytes, 5..<7),
              let day = number(bytes, 8..<10),
              let hour = number(bytes, 11..<13),
              let minute = number(bytes, 14..<16),
              let second = number(bytes, 17..<19),
              (1...12).contains(month),
              (0...23).contains(hour),
              (0...59).contains(minute),
              (0...59).contains(second),
              (1...daysInMonth(year: year, month: month)).contains(day)
        else { return nil }

        // Optional fractional second of 1–9 digits before the `Z`.
        var nanoseconds = 0
        if bytes[19] == UInt8(ascii: ".") {
            // Minus the trailing `Z`: the fraction occupies 20..<count-1.
            let fractionDigits = bytes.count - 21
            guard (1...maxFractionDigits).contains(fractionDigits) else { return nil }
            var scale = 100_000_000 // 10^(9-1): the first digit is 100 ms
            for index in 20..<(20 + fractionDigits) {
                guard let digit = singleDigit(bytes[index]) else { return nil }
                nanoseconds += digit * scale
                scale /= 10
            }
        } else {
            // Whole seconds: the `Z` must directly follow the seconds.
            guard bytes.count == 20 else { return nil }
        }

        // Proleptic Gregorian conversion (T-011b review round 1):
        // `Calendar(identifier: .gregorian)` uses the Julian/Gregorian
        // cutover, so it shifts valid timestamps before 1582-10-15 — e.g.
        // `1500-03-01T00:00:00Z` would resolve ten days late. The instant
        // is computed from a day count instead, which is proleptic
        // Gregorian by construction and matches `daysInMonth` above.
        let days = WireDate.days(fromEpoch: year, month: month, day: day)
        let seconds = days * 86_400 + hour * 3_600 + minute * 60 + second
        return Date(timeIntervalSince1970:
                        TimeInterval(seconds)
                        + TimeInterval(nanoseconds) / 1_000_000_000)
    }

    /// Days from the Unix epoch (1970-01-01) to `year-month-day` in the
    /// proleptic Gregorian calendar — Howard Hinnant's `days_from_civil`.
    /// Negative for earlier dates. Leap years follow the proleptic rule
    /// (divisible by 4, not by 100 unless by 400), matching
    /// `daysInMonth(year:month:)`.
    private static func days(fromEpoch year: Int, month: Int, day: Int) -> Int {
        // March-based year: January and February belong to the previous
        // year, which makes the day-of-year arithmetic uniform.
        let shiftedYear = year - (month <= 2 ? 1 : 0)
        // Floor division by 400 for negative years: the standard trick is
        // to subtract 399 before the (truncating) division.
        let era = (shiftedYear >= 0 ? shiftedYear : shiftedYear - 399) / 400
        let yearOfEra = shiftedYear - era * 400 // 0...399
        // Day of year from March 1 (0...365) under the proleptic calendar.
        let dayOfYear = (153 * (month + (month > 2 ? -3 : 9)) + 2) / 5 + day - 1
        let dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    /// Format a date as an RFC 3339 UTC timestamp with fractional seconds.
    public static func format(_ date: Date) -> String {
        fractionalFormatter.string(from: date)
    }

    /// The decimal value of `bytes[range]`, or nil when any byte is not a
    /// digit.
    private static func number(_ bytes: [UInt8], _ range: Range<Int>) -> Int? {
        var value = 0
        for index in range {
            guard let digit = singleDigit(bytes[index]) else { return nil }
            value = value * 10 + digit
        }
        return value
    }

    private static func singleDigit(_ byte: UInt8) -> Int? {
        guard byte >= UInt8(ascii: "0"), byte <= UInt8(ascii: "9") else { return nil }
        return Int(byte - UInt8(ascii: "0"))
    }

    /// The number of days in a proleptic-Gregorian month (the calendar the
    /// timestamps use), leap years included.
    private static func daysInMonth(year: Int, month: Int) -> Int {
        switch month {
        case 1, 3, 5, 7, 8, 10, 12: return 31
        case 4, 6, 9, 11: return 30
        default: // 2
            let leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
            return leap ? 29 : 28
        }
    }
}

/// Shared JSON coding configuration for the contract: canonical-UTC
/// timestamp decoding (whole and 1–9 fractional digits, literal `Z`) and
/// fractional-second encoding.
public enum WireCoding {
    public static func makeDecoder() -> JSONDecoder {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            let container = try decoder.singleValueContainer()
            let text = try container.decode(String.self)
            guard let date = WireDate.parse(text) else {
                throw DecodingError.dataCorrupted(
                    DecodingError.Context(
                        codingPath: decoder.codingPath,
                        debugDescription:
                            "Not a canonical UTC timestamp (uppercase T and Z, "
                            + "0–9 fractional digits): \(text)"
                    ))
            }
            return date
        }
        return decoder
    }

    public static func makeEncoder() -> JSONEncoder {
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .custom { date, encoder in
            var container = encoder.singleValueContainer()
            try container.encode(WireDate.format(date))
        }
        return encoder
    }
}

/// `{origin:"seed"}` or `{origin:"generated", provider, model, promptVersion}`.
public struct CardProvenance: Codable, Sendable, Equatable {
    public enum Origin: String, Codable, Sendable {
        case seed
        case generated
    }

    public var origin: Origin
    public var provider: String?
    public var model: String?
    public var promptVersion: String?

    public init(origin: Origin, provider: String? = nil, model: String? = nil,
                promptVersion: String? = nil) {
        self.origin = origin
        self.provider = provider
        self.model = model
        self.promptVersion = promptVersion
    }
}

/// The immutable `{phrase, language}` source of a card.
public struct CardSource: Codable, Sendable, Equatable {
    public var phrase: String
    public var language: String

    public init(phrase: String, language: String) {
        self.phrase = phrase
        self.language = language
    }
}

/// One ranked equivalent: position in the list is the rank.
public struct CardVariant: Codable, Sendable, Equatable {
    public var phrase: String
    public var register: String
    public var closenessNote: String
    public var example: String

    public init(phrase: String, register: String, closenessNote: String, example: String) {
        self.phrase = phrase
        self.register = register
        self.closenessNote = closenessNote
        self.example = example
    }
}

/// A phrase to avoid for a target, with the reason.
public struct CardWarning: Codable, Sendable, Equatable {
    public var phrase: String
    public var note: String

    public init(phrase: String, note: String) {
        self.phrase = phrase
        self.note = note
    }
}

/// One target language block (`de` first, then `en`).
public struct CardTarget: Codable, Sendable, Equatable {
    public var language: String
    public var variants: [CardVariant]
    public var warnings: [CardWarning]

    public init(language: String, variants: [CardVariant], warnings: [CardWarning]) {
        self.language = language
        self.variants = variants
        self.warnings = warnings
    }
}

/// Origin treatment: `imagery` versus `unknown`, with an explanatory note.
public struct CardOrigin: Codable, Sendable, Equatable {
    public var status: String
    public var note: String

    public init(status: String, note: String) {
        self.status = status
        self.note = note
    }
}

/// `CardContent` per `contract/card-content.schema.json`: the shape used for
/// provider final output, persisted content, and PUT bodies.
public struct CardContent: Codable, Sendable, Equatable {
    public var source: CardSource
    public var meaning: String
    public var targets: [CardTarget]
    public var usageNotes: [String]
    public var origin: CardOrigin

    public init(source: CardSource, meaning: String, targets: [CardTarget],
                usageNotes: [String], origin: CardOrigin) {
        self.source = source
        self.meaning = meaning
        self.targets = targets
        self.usageNotes = usageNotes
        self.origin = origin
    }
}

/// The `Card` envelope on the wire: `{id, revision, updatedAt, provenance,
/// content}`. `id` is a UUID string; `updatedAt` is RFC 3339 UTC with whole
/// or fractional seconds.
public struct CardEnvelope: Codable, Sendable, Equatable {
    public var id: UUID
    public var revision: Int
    public var updatedAt: Date
    public var provenance: CardProvenance
    public var content: CardContent

    public init(id: UUID, revision: Int, updatedAt: Date,
                provenance: CardProvenance, content: CardContent) {
        self.id = id
        self.revision = revision
        self.updatedAt = updatedAt
        self.provenance = provenance
        self.content = content
    }
}

/// A card together with the strong ETag (`"<revision>"`) from `GET /cards/{id}`.
public struct FetchedCard: Sendable, Equatable {
    public var card: CardEnvelope
    /// The strong ETag header value, quotes included (for example `"3"`).
    public var etag: String

    public init(card: CardEnvelope, etag: String) {
        self.card = card
        self.etag = etag
    }
}

/// Whether a completed lookup was served from storage or generated.
public enum ServedFrom: String, Codable, Sendable {
    case stored
    case generated
}

/// The JSON error envelope `{code, message, retryable}` used before a stream
/// starts and for `lookup_error` stream events.
public struct ErrorEnvelope: Codable, Sendable, Equatable {
    public var code: String
    public var message: String
    public var retryable: Bool

    public init(code: String, message: String, retryable: Bool) {
        self.code = code
        self.message = message
        self.retryable = retryable
    }
}

/// `POST /lookups` body: `{phrase, sourceLanguage:"ru", targetLanguages:["de","en"]}`.
/// Target order is fixed by the contract.
public struct LookupRequest: Encodable, Sendable, Equatable {
    public var phrase: String
    public var sourceLanguage: String
    public var targetLanguages: [String]

    public init(phrase: String) {
        self.phrase = phrase
        self.sourceLanguage = "ru"
        self.targetLanguages = ["de", "en"]
    }
}

/// `preview` event payload: one interpreted meaning and one ranked target
/// variant, with the same field types as `CardContent`.
public struct PreviewEvent: Codable, Sendable, Equatable {
    public var meaning: String
    public var language: String
    public var variant: CardVariant

    public init(meaning: String, language: String, variant: CardVariant) {
        self.meaning = meaning
        self.language = language
        self.variant = variant
    }
}

/// `accepted` event payload.
///
/// The durable job contract (docs/plan/mvp-lookup-job-contract.md §5)
/// names the started lookup's identifier `jobId`; the request-stream
/// contract called the same thing `requestId`. The client keeps the one
/// `requestId` property for either spelling — the identifier of the
/// started lookup, whatever the contract version calls it. Decoding
/// requires *exactly one* of the two members: a frame carrying both, or
/// neither, is rejected rather than guessed between.
public struct AcceptedEvent: Codable, Sendable, Equatable {
    public var requestId: UUID

    public init(requestId: UUID) {
        self.requestId = requestId
    }

    private enum CodingKeys: String, CodingKey {
        case requestId
        case jobId
    }

    public init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        // `contains` reports member *presence*, so an explicit null still
        // counts as present: a frame pairing one UUID with a null in the
        // other field carries both members and is rejected, exactly as
        // two UUIDs are.
        let hasRequestId = container.contains(.requestId)
        let hasJobId = container.contains(.jobId)
        guard hasRequestId != hasJobId else {
            throw DecodingError.dataCorrupted(DecodingError.Context(
                codingPath: decoder.codingPath,
                debugDescription: hasRequestId
                    ? "accepted carries both requestId and jobId"
                    : "accepted carries neither requestId nor jobId"
            ))
        }
        self.requestId = try container.decode(UUID.self,
                                              forKey: hasRequestId ? .requestId : .jobId)
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(requestId, forKey: .requestId)
    }
}

/// `complete` event payload: the persisted card and where it came from.
public struct CompleteEvent: Codable, Sendable, Equatable {
    public var card: CardEnvelope
    public var servedFrom: ServedFrom

    public init(card: CardEnvelope, servedFrom: ServedFrom) {
        self.card = card
        self.servedFrom = servedFrom
    }
}

/// One `GET /history` item. `id` and the page cursor are decimal strings so
/// bigint precision is preserved; `cardId` is the card UUID string when the
/// lookup completed, nil otherwise. `outcome` is `completed` for a completed
/// lookup and the failure code otherwise.
public struct HistoryItem: Codable, Sendable, Equatable {
    public var id: String
    public var cardId: UUID?
    public var phrase: String
    public var sourceLanguage: String?
    public var lookedUpAt: Date
    public var outcome: String

    public init(id: String, cardId: UUID?, phrase: String, sourceLanguage: String?,
                lookedUpAt: Date, outcome: String = "completed") {
        self.id = id
        self.cardId = cardId
        self.phrase = phrase
        self.sourceLanguage = sourceLanguage
        self.lookedUpAt = lookedUpAt
        self.outcome = outcome
    }

    public init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.id = try container.decode(String.self, forKey: .id)
        self.cardId = try container.decodeIfPresent(UUID.self, forKey: .cardId)
        self.phrase = try container.decode(String.self, forKey: .phrase)
        self.sourceLanguage = try container.decodeIfPresent(String.self, forKey: .sourceLanguage)
        self.lookedUpAt = try Self.decodeLookedUpAt(container)
        self.outcome = try container.decodeIfPresent(String.self, forKey: .outcome) ?? "completed"
        guard (self.outcome == "completed") == (self.cardId != nil) else {
            throw DecodingError.dataCorrupted(DecodingError.Context(
                codingPath: decoder.codingPath,
                debugDescription: "HistoryItem outcome \(self.outcome) does not match cardId presence"
            ))
        }
    }

    /// Decode `lookedUpAt` from either a canonical UTC string (the wire form
    /// `WireCoding` decodes) or a reference-date number (the form the plain
    /// `JSONEncoder`/`JSONDecoder` pair the local history file uses).
    private static func decodeLookedUpAt(_ container: KeyedDecodingContainer<CodingKeys>) throws -> Date {
        if let date = try? container.decode(Date.self, forKey: .lookedUpAt) {
            return date
        }
        if let text = try? container.decode(String.self, forKey: .lookedUpAt),
           let date = WireDate.parse(text) {
            return date
        }
        if let seconds = try? container.decode(Double.self, forKey: .lookedUpAt) {
            return Date(timeIntervalSinceReferenceDate: seconds)
        }
        // Re-run the typed decode so the error names the real cause.
        return try container.decode(Date.self, forKey: .lookedUpAt)
    }

    private enum CodingKeys: String, CodingKey {
        case id, cardId, phrase, sourceLanguage, lookedUpAt, outcome
    }
}

/// `GET /history` response: `{items, nextBefore}`. `nextBefore` is null at
/// the end of history; IDs sort descending and `before` is exclusive.
public struct HistoryPage: Codable, Sendable, Equatable {
    public var items: [HistoryItem]
    public var nextBefore: String?

    public init(items: [HistoryItem], nextBefore: String?) {
        self.items = items
        self.nextBefore = nextBefore
    }
}

/// A decoded semantic event from a lookup stream. Unknown event names map to
/// `.unknown` so forward-compatible servers do not break the client.
public enum ServerEvent: Sendable, Equatable {
    case accepted(AcceptedEvent)
    case preview(PreviewEvent)
    case complete(CompleteEvent)
    case lookupError(ErrorEnvelope)
    case unknown(name: String)

    /// Terminal events end the stream: exactly one per open stream.
    public var isTerminal: Bool {
        switch self {
        case .complete, .lookupError:
            return true
        case .accepted, .preview, .unknown:
            return false
        }
    }
}

/// Failure to map an SSE frame onto a typed event.
public struct ServerEventError: Error, Equatable, Sendable {
    /// The frame's event name.
    public var eventName: String
    /// The raw frame data that could not be decoded.
    public var data: String
    /// Why decoding failed.
    public var reason: String

    public init(eventName: String, data: String, reason: String) {
        self.eventName = eventName
        self.data = data
        self.reason = reason
    }
}

extension ServerEvent {
    /// Decode one SSE frame. Unknown event names are preserved as `.unknown`
    /// for forward compatibility; a known name with undecodable data throws
    /// `ServerEventError`.
    public init(frame: SSEFrame) throws {
        let decoder = WireCoding.makeDecoder()
        func decode<T: Decodable>(_ type: T.Type, as name: String) throws -> T {
            guard let body = frame.data.data(using: .utf8) else {
                throw ServerEventError(eventName: name, data: frame.data,
                                       reason: "frame data is not valid UTF-8")
            }
            do {
                return try decoder.decode(type, from: body)
            } catch {
                throw ServerEventError(eventName: name, data: frame.data,
                                       reason: String(describing: error))
            }
        }
        switch frame.event {
        case "accepted":
            self = .accepted(try decode(AcceptedEvent.self, as: frame.event))
        case "preview":
            self = .preview(try decode(PreviewEvent.self, as: frame.event))
        case "complete":
            self = .complete(try decode(CompleteEvent.self, as: frame.event))
        case "lookup_error":
            self = .lookupError(try decode(ErrorEnvelope.self, as: frame.event))
        default:
            self = .unknown(name: frame.event)
        }
    }
}