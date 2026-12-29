import Foundation

/// The outcome values a history row can carry, and the mapping from a
/// lookup failure code to the outcome a local history row records.
public enum HistoryOutcome {
    /// The server error codes that may appear verbatim as a local history
    /// outcome, plus `completed`.
    public static let serverCodes: Set<String> = [
        "completed",
        "invalid_request",
        "missing_idempotency_key",
        "unauthorized",
        "job_unauthorized",
        "lookup_in_progress",
        "idempotency_conflict",
        "rate_limited",
        "busy",
        "storage_failure",
        "unsupported_phrase",
        "invalid_provider_output",
        "provider_timeout",
        "provider_unavailable",
        "provider_uncertain",
    ]

    /// Map a failure code to a local history outcome: the code itself when
    /// it is one of the server codes, and the local-only `no_response`
    /// otherwise.
    public static func local(_ code: String) -> String {
        serverCodes.contains(code) ? code : "no_response"
    }
}
