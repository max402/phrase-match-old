package app.phrasematch.identity

import app.phrasematch.domain.TargetLanguage
import java.util.UUID

/**
 * GH-156: the identity-side types of the principal-scoped MVP data path —
 * the owner identifier history rows are scoped to, and the server-owned
 * preferences value. They live in this one file because the ticket names it
 * as the identity home of the principal-data types. The persistence seam
 * [JooqPrincipalDataStore] implements moved to `PrincipalDataStore.kt` in
 * GH-289, which names that file after the seam.
 */

/**
 * The identifier a lookup-history row is scoped to: the principal id of the
 * [SessionPrincipal] whose session produced the lookup. A distinct type
 * rather than a bare UUID so the owner parameter of a scoped read or write
 * cannot be confused with a session row id or a card id at a call site.
 */
data class LookupOwnerId(val value: UUID)

/**
 * The server-owned preferences a principal can read and write (owner
 * decision 2026-12-20, "all defaults", Default A): the target language
 * selection and the UI language. The approved defaults are the current PoC
 * configuration — the fixed `de, en` target pair and an English UI.
 *
 * The value is typed and closed: the two fields above are the whole
 * approved set, [DomainJson]'s strict wire rules refuse unknown or missing
 * properties on the way in, and a principal who has never saved receives
 * [DEFAULT] — there is no stored row to read. The target list must be a
 * non-empty set of distinct contract labels; its order is the principal's
 * own and is preserved as submitted.
 */
data class UserPreferences(
    val targetLanguages: List<TargetLanguage>,
    val uiLanguage: String,
) {
    init {
        require(targetLanguages.isNotEmpty()) { "target languages must not be empty" }
        require(targetLanguages.distinct().size == targetLanguages.size) {
            "target languages must not repeat a label"
        }
        require(UI_LANGUAGE_TAG.matches(uiLanguage)) {
            "ui language must be a simple language tag such as \"en\" or \"pt-BR\", got \"$uiLanguage\""
        }
    }

    companion object {
        /** A simple BCP-47-shaped tag: a 2–3 letter language, optional subtags. */
        private val UI_LANGUAGE_TAG = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")

        /**
         * The approved defaults: the current PoC target pair and an English UI.
         * Declared after [UI_LANGUAGE_TAG] on purpose: companion properties
         * initialize in order, and constructing [DEFAULT] runs the `init`
         * validation above.
         */
        val DEFAULT = UserPreferences(listOf(TargetLanguage.DE, TargetLanguage.EN), "en")
    }
}
