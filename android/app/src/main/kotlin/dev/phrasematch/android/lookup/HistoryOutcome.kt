package dev.phrasematch.android.lookup

import dev.phrasematch.android.contract.WireValidation

/** The history outcome a failed lookup is recorded with (feature 3, rule 4):
 *  the server's own code when the failure carries one of the 15 history
 *  outcomes, `invalid_request` for locally refused input, and the
 *  local-only `no_response` for every other failure this device classified. */
fun localOutcome(failure: MobileFailure): String =
    when (failure) {
        is MobileFailure.Generation -> if (failure.code in WireValidation.HISTORY_OUTCOMES) failure.code else "no_response"
        is MobileFailure.Http -> if (failure.code in WireValidation.HISTORY_OUTCOMES) failure.code else "no_response"
        is MobileFailure.InvalidInput -> "invalid_request"
        else -> "no_response"
    }
