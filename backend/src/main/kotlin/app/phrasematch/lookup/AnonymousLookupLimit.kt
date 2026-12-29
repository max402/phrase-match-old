package app.phrasematch.lookup

import app.phrasematch.domain.LookupKey
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.LookupRateLimit
import app.phrasematch.storage.RateLimitDecision
import java.time.Instant
import org.springframework.stereotype.Service

/**
 * #399: the anonymous admission checks of #309, over [LookupRateLimit] and
 * the card library. The submit route calls this service and never the rate
 * limit store directly, which is what keeps the `http` tree free of new
 * `storage` imports: the checks are a lookup concern, and the storage seam
 * stays on the implementation side.
 *
 * Signed-in writers skip every limit in this ticket, so the route consults
 * this service only for an anonymous submit — no account principal.
 *
 * A stored hit spends no generation allowance: a phrase the card library
 * already holds needs no provider call, so admitting it costs the caller no
 * generation slot. A miss is counted when the check admits it, before the
 * ledger decides admission, so a miss that then answers `409` still spends
 * its allowance.
 */
@Service
class AnonymousLookupLimit(
    private val rateLimit: LookupRateLimit,
    private val cards: CardStore,
) {

    /** Whether one anonymous submit may proceed under both scopes' limits. */
    fun admitSubmit(deviceTokenDigest: ByteArray, remoteAddr: String): Boolean =
        rateLimit.checkSubmit(deviceTokenDigest, remoteAddr, Instant.now()) != RateLimitDecision.Limited

    /**
     * Whether one anonymous generation may proceed: a stored hit is admitted
     * without counting, and a miss only when both scopes have room.
     */
    fun admitGeneration(deviceTokenDigest: ByteArray, remoteAddr: String, key: LookupKey): Boolean {
        if (cards.findCard(key) != null) {
            return true
        }
        return rateLimit.checkGeneration(deviceTokenDigest, remoteAddr, Instant.now()) != RateLimitDecision.Limited
    }
}
