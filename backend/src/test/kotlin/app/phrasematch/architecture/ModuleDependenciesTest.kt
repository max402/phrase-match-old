package app.phrasematch.architecture

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption.DoNotIncludeTests
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Enforces the package-boundary policy for the production code (#144).
 *
 * The ten package trees — http, domain, identity, lookup, provider, storage,
 * community, moderation, audit, knowledge — may depend on each other only
 * along the edges in [ALLOWED_CROSS_TREE_EDGES]; same-tree dependencies are
 * always allowed. GH-164 adds the moderation and audit trees: the administration
 * controller routes to the moderation service, the moderation service is
 * typed with the identity admin principal and the community proposal value,
 * storage implements the moderation seam and touches only it and the values
 * it is typed with, and the audit tree has no outgoing cross-tree edge.
 * GH-351 retires the audit-write seam: the audit tree keeps only the
 * AuditEntry value, and storage's insertAuditEntry writes it on the audited
 * action's transaction.
 * Twelve of the edges are further restricted to named types (including their
 * nested types) in [RESTRICTED_EDGES], and the http and lookup trees may not
 * reach into the live provider implementation at all. GH-160 adds the
 * community tree: the http tree routes to the community service, the
 * community tree reaches the domain text rules and the identity session
 * principal its service methods are typed with, and the storage tree
 * implements the community store seam and touches only the seam and the
 * values it is typed with. GH-161 extends the same storage-to-community
 * restriction to the proposal store seam: JooqProposalStore implements
 * ProposalStore and touches only the seam and the draft, result and
 * proposal values it is typed with. GH-162 extends the same
 * storage-to-community restriction to the reporting store seam:
 * JooqCommunityStore implements ReportingStore and touches only the seam
 * and the target, reason, report and result values it is typed with. GH-153
 * adds two edges, each restricted to
 * named types: lookup towards the identity owner identifier its job seam is typed
 * with, and storage towards the lookup-job seam it implements the way it
 * implements the session, principal-data and account seams — values in, values
 * out, no worker scheduling and no provider type crossing it. lookup's edge
 * towards storage is not new — it already carried the card-store ports — so the
 * two trees now reference each other, and the storage-to-lookup type list is held
 * to that seam and the values it is typed with. GH-158 adds one seam to that list,
 * for the same reason: the transaction that commits a job's card, its one history
 * row, its terminal event and its terminal status lives on the implementation side
 * because it is one database transaction, while the seam and the outcome values it
 * is typed with stay on the caller's side — so storage reaches JobResultCommit,
 * ValidatedLookupResult and CommittedLookup and nothing else in lookup beyond the
 * job-ledger types #153 already named. GH-352 adds the knowledge tree to the
 * matrix: the http tree routes to the knowledge lookup service, the storage
 * tree implements the knowledge seams and touches only them and the values
 * they are typed with, the provider tree reaches the knowledge embedding
 * value its port is typed with (restricted, the only knowledge edge #167
 * added), and the knowledge tree's only outgoing cross-tree edge is towards
 * domain. lookup's own edge towards storage still
 * carries only the card-store ports, one of which (#4's validated-generation
 * value) is what the completed case of that seam's input arrives as. The identity
 * tree's only outgoing cross-tree edge is towards domain (GH-156: the
 * principal-data value types
 * are typed with the contract's own domain types); it still may not import a
 * concrete storage or HTTP implementation. The root composition package
 * (`app.phrasematch` itself) sits outside the six-tree matrix: its
 * dependencies neither count towards nor away from the policy.
 *
 * Only direct dependencies between project classes are checked; framework
 * and JDK imports are outside this rule.
 */
class ModuleDependenciesTest {

    companion object {
        private const val ROOT_PACKAGE = "app.phrasematch"

        /** Compiled production classes of the current Gradle project, no tests. */
        private val PRODUCTION_CLASSES: JavaClasses = ClassFileImporter()
            .withImportOption(DoNotIncludeTests())
            .importPackages(ROOT_PACKAGE)

        private val TREES =
            listOf("http", "domain", "identity", "lookup", "provider", "storage", "community", "moderation", "audit", "knowledge")

        /**
         * The allowed cross-tree edges. Any edge not listed here — including
         * every edge out of domain — is a violation.
         */
        private val ALLOWED_CROSS_TREE_EDGES: Map<String, Set<String>> = mapOf(
            // GH-160: http routes to the community service the same way it
            // routes to the identity services it already reaches. GH-164:
            // the administration controller routes to the moderation service
            // the same way. GH-352: the knowledge controller routes to the
            // stored lookup service the same way.
            "http" to setOf("domain", "lookup", "storage", "identity", "community", "moderation", "knowledge"),
            // GH-153: lookup gains the identity owner identifier its job seam is
            // typed with, restricted to that identifier alone. Its edge towards
            // storage already carried the card-store ports; the seam declared here
            // is what the storage edge below implements.
            "lookup" to setOf("domain", "identity", "provider", "storage"),
            // GH-352: the provider tree reaches the knowledge embedding value
            // its port is typed with — the only knowledge edge #167 added,
            // restricted below to that value.
            "provider" to setOf("domain", "knowledge"),
            // GH-153: storage implements the lookup-job ledger seam the same way
            // it implements the session, principal-data and account seams — the
            // interface lives on the caller's side and the implementation reaches
            // only it and the values it is typed with.
            // GH-160: storage implements the community store seam the same way
            // it implements the session, principal-data, account and job-store
            // seams — the interface lives on the caller's side and the
            // implementation reaches only it and the values it is typed with.
            // GH-164: storage implements the proposal-moderation seam the
            // same way, and writes the audit entry inside the decision's one
            // transaction. GH-351: the audit-write seam is gone — the audit
            // tree keeps only the AuditEntry value, and storage's
            // insertAuditEntry writes it on the audited action's transaction.
            // GH-352: storage implements the knowledge stored-lookup and
            // sense-candidate seams the same way — JooqKnowledgeStore and
            // JooqSenseCandidateSearch reach only the seams and the values
            // they are typed with.
            "storage" to setOf("domain", "identity", "lookup", "community", "moderation", "audit", "knowledge"),
            // GH-156: the identity tree's principal-data value types
            // (UserPreferences and the PrincipalDataStore seam) are typed
            // with the contract's own domain types; identity still has no
            // edge towards storage or http.
            "identity" to setOf("domain"),
            // GH-160: the community tree reaches the domain text rules (the
            // comment bound is counted in code points) and the identity
            // session principal its service methods are typed with; it has no
            // edge towards http, lookup, provider, or storage.
            "community" to setOf("domain", "identity"),
            // GH-164: the moderation tree reaches the identity admin principal
            // its service methods are typed with and the community proposal
            // value its queue and verdicts carry; it has no edge towards
            // http, lookup, provider, storage, or audit — the audit append
            // happens inside the store's transaction, not the service's.
            // GH-165: and the domain text rules — the admin edit bounds are
            // counted in code points with the same rule #160 and #161 use.
            "moderation" to setOf("identity", "community", "domain"),
            // GH-164: the audit tree is the seam's own types and JDK values;
            // it has no outgoing cross-tree edge at all.
            "audit" to emptySet(),
            // GH-352: the knowledge tree is the seed shapes, the stored
            // lookup port and its service, and the retrieval seam's own
            // types; its only outgoing cross-tree edge is towards domain
            // (the text rules and the JSON reader the seed parses with).
            "knowledge" to setOf("domain"),
            "domain" to emptySet(),
        )

        /**
         * Cross-tree edges that are only allowed towards the listed named
         * types and their nested types. Keys are (source tree, target tree)
         * pairs; an edge absent from this map is allowed in full.
         */
        private val RESTRICTED_EDGES: Map<Pair<String, String>, List<String>> = mapOf(
            // #309 extends this edge by exactly what the job submit's anonymous
            // rate limits need and nothing else: the rate-limit ledger seam and
            // the verdict it answers with, and the card-store port the route
            // reads a stored hit through. No concrete store implementation may
            // enter http through this edge, and no other port joins it.
            ("http" to "storage") to listOf(
                "app.phrasematch.storage.CardLibrary",
                "app.phrasematch.storage.CardEdit",
                "app.phrasematch.storage.CardEditOutcome",
                "app.phrasematch.storage.CardStore",
                "app.phrasematch.storage.LookupRateLimit",
                "app.phrasematch.storage.RateLimitDecision",
            ),
            ("lookup" to "storage") to listOf(
                "app.phrasematch.storage.CardStore",
                "app.phrasematch.storage.GeneratedCard",
            ),
            // GH-166: the durable generation pipeline reaches the
            // knowledge-generation port and the request, result and failure
            // values it is typed with — the same shape as the synchronous
            // lookup port's entries above, for the job path's adapter.
            ("lookup" to "provider") to listOf(
                "app.phrasematch.provider.LookupProvider",
                "app.phrasematch.provider.ProviderRequest",
                "app.phrasematch.provider.ProviderResult",
                "app.phrasematch.provider.ProviderFailure",
                "app.phrasematch.provider.PreviewSink",
                "app.phrasematch.provider.KnowledgeGenerationProvider",
                "app.phrasematch.provider.KnowledgeGenerationRequest",
                "app.phrasematch.provider.KnowledgeGenerationResult",
                "app.phrasematch.provider.KnowledgeGenerationFailure",
                // GH-169: the worker configuration reads the live adapter's own selection
                // rule so the worker and an ordinary live provider cannot both be on — the
                // provider tree's settings document, not another provider implementation.
                "app.phrasematch.provider.KnowledgeProviderConfiguration",
            ),
            // GH-155: the storage tree implements the session persistence seam
            // and reads back only what that seam defines; nothing else in
            // storage may depend on the identity tree. GH-156 extends the
            // same pattern to the principal-data seam: JooqPrincipalDataStore
            // implements PrincipalDataStore and touches only the seam, its
            // owner identifier, the resolved principal, and the typed
            // preferences value. GH-159 adds the account-link seam the sign-in
            // exchange works through, which JooqSessionStore implements in the
            // same unit of work as the session rows and the caller's nonce, the
            // verified identity value that seam is typed with, and the refusal
            // the seam's own nonce check raises — which stays that seam's
            // verdict rather than becoming a storage failure. GH-171 adds the
            // soft-delete seam the deletion service works through, which
            // JooqSessionStore implements in the one transaction that marks
            // the account row and revokes the account's sessions. GH-290 adds
            // the restore offer the exchange's recovery judgment raises from
            // inside that transaction: the seam's verdict, like the 401 next
            // to it, and the only new edge the recovery window adds — the
            // window's length stays on the identity side, computed into the
            // cutoff the exchange hands the store.
            ("storage" to "identity") to listOf(
                "app.phrasematch.identity.SessionStore",
                "app.phrasematch.identity.StoredSession",
                "app.phrasematch.identity.PrincipalDataStore",
                "app.phrasematch.identity.LookupOwnerId",
                "app.phrasematch.identity.SessionPrincipal",
                "app.phrasematch.identity.UserPreferences",
                "app.phrasematch.identity.GoogleAccountStore",
                "app.phrasematch.identity.VerifiedGoogleIdentity",
                "app.phrasematch.identity.GoogleTokenRejectedException",
                "app.phrasematch.identity.AccountDeletionStore",
                "app.phrasematch.identity.AccountDeletionPendingException",
            ),
            // GH-153: the lookup-job seam is typed with the owner identifier this
            // ticket names — how §4's device token becomes one is the route
            // ticket's to settle; nothing else in the identity tree may enter the
            // lookup tree.
            ("lookup" to "identity") to listOf(
                "app.phrasematch.identity.LookupOwnerId",
            ),
            // GH-153: JooqLookupJobStore implements LookupJobStore and touches
            // only the seam and the job, claim, event and result values it is
            // typed with — the same shape as storage-to-identity above. The job's
            // status, lease and event numbers are storage's own business, and no
            // worker scheduling or provider type may enter through this edge. GH-154
            // extends it by exactly one seam: JooqGenerationQuota implements
            // GenerationQuota and touches only that seam and the typed
            // QuotaDecision verdicts it answers with. GH-158 extends the same shape
            // to the transaction that commits a claimed job's outcome:
            // JooqJobResultCommit implements the lookup-side seam and reads back
            // only what that seam defines, its claim, and the event values the
            // ledger already named — the terminal status, the history row and the
            // card row it writes are storage's own business, and a lost claim is
            // that seam's verdict rather than a storage failure. The list below is
            // the whole edge and must not grow: lookup already depends on storage's
            // card ports, so the two trees reference each other and this is the
            // only thing keeping that cycle small.
            ("storage" to "lookup") to listOf(
                "app.phrasematch.lookup.LookupJobStore",
                "app.phrasematch.lookup.LookupJob",
                "app.phrasematch.lookup.LookupJobStatus",
                "app.phrasematch.lookup.JobClaim",
                "app.phrasematch.lookup.LookupJobEvent",
                "app.phrasematch.lookup.LookupJobEventData",
                "app.phrasematch.lookup.LookupJobEventKind",
                "app.phrasematch.lookup.SubmitJobResult",
                "app.phrasematch.lookup.AppendEventResult",
                "app.phrasematch.lookup.GenerationQuota",
                "app.phrasematch.lookup.QuotaDecision",
                // GH-158: the terminal-result commit and the two outcome values it is
                // typed with — the whole new edge, and no stream-side result type,
                // service or sink with them.
                "app.phrasematch.lookup.JobResultCommit",
                "app.phrasematch.lookup.ValidatedLookupResult",
                "app.phrasematch.lookup.CommittedLookup",
                // GH-169: claimNext answers the claim alone, so the ledger rather than the
                // worker maps the claimed row's admission record: readAdmittedWork returns
                // the JobWork (owner plus submitted request) the processing pipeline takes.
                "app.phrasematch.lookup.JobWork",
                // #309: the anonymous rate-limit store reads the four limits its
                // ledger charges against off the settings the lookup tree binds.
                // The seam and its verdicts stay on the storage side of this
                // edge, and no controller or route type enters storage with them.
                "app.phrasematch.lookup.LookupRateLimitProperties",
            ),
            // GH-352: the embedding adapter is typed with the knowledge
            // tree's versioned vector value alone — the retrieval port and
            // the seed shapes never enter provider through this edge.
            ("provider" to "knowledge") to listOf(
                "app.phrasematch.knowledge.EmbeddingVector",
            ),
            // GH-160: the community service is typed with the identity tree's
            // session principal alone — how a credential resolves stays the
            // identity tree's, and no other identity type may enter community.
            ("community" to "identity") to listOf(
                "app.phrasematch.identity.SessionPrincipal",
            ),
            // GH-160: JooqCommunityStore implements the CommunityStore seam and
            // touches only the seam and the stored values it is typed with —
            // the same shape as storage-to-identity and storage-to-lookup above.
            // The verdicts (401, 403, 404) are the community service's, and no
            // controller or service type may enter storage through this edge.
            // GH-161 extends the same pattern to the proposal store seam:
            // JooqProposalStore implements ProposalStore and touches only the
            // seam and the draft, result and proposal values it is typed with.
            // GH-162 extends it again to the reporting store seam:
            // JooqCommunityStore implements ReportingStore and touches only
            // the seam and the target, reason, report and result values it is
            // typed with.
            // #380 extends the community seam again: JooqCommunityStore
            // implements the counterpart-like read and is typed with the
            // CounterpartLike value the seam answers.
            ("storage" to "community") to listOf(
                "app.phrasematch.community.CommunityStore",
                "app.phrasematch.community.LikeState",
                "app.phrasematch.community.CounterpartLike",
                "app.phrasematch.community.Comment",
                "app.phrasematch.community.CommentPage",
                "app.phrasematch.community.ProposalStore",
                "app.phrasematch.community.Proposal",
                "app.phrasematch.community.ProposalDraft",
                "app.phrasematch.community.SubmitProposalResult",
                "app.phrasematch.community.ReportingStore",
                "app.phrasematch.community.Report",
                "app.phrasematch.community.ReportResult",
                "app.phrasematch.community.ReportTarget",
                "app.phrasematch.community.ReportTargetType",
                "app.phrasematch.community.ReportReason",
            ),
            // GH-164: JooqAuditStore implements the proposal-moderation seam
            // and touches only the seam and the values it is typed with — the
            // decision input, the outcome verdicts, and the action vocabulary
            // the audit action and the status transition are spelled with.
            // The moderation service and its route verdicts (ModerationResult,
            // ProposalDecision) never enter storage through this edge.
            // GH-165 extends the same edge by exactly the report-moderation
            // and content-moderation seams JooqCommunityStore and
            // JooqKnowledgeStore implement, and the decision, command,
            // outcome, target and action values they are typed with.
            ("storage" to "moderation") to listOf(
                "app.phrasematch.moderation.ProposalModerationStore",
                "app.phrasematch.moderation.ModerationDecision",
                "app.phrasematch.moderation.DecideProposalOutcome",
                "app.phrasematch.moderation.ModerationAction",
                "app.phrasematch.moderation.ReportModerationStore",
                "app.phrasematch.moderation.CommentModerationStore",
                "app.phrasematch.moderation.SenseModerationStore",
                "app.phrasematch.moderation.ReportDecisionCommand",
                "app.phrasematch.moderation.DecideReportOutcome",
                "app.phrasematch.moderation.CommentModerationCommand",
                "app.phrasematch.moderation.ModerateCommentOutcome",
                "app.phrasematch.moderation.SenseModerationCommand",
                "app.phrasematch.moderation.ModerateSenseOutcome",
                "app.phrasematch.moderation.ContentDecision",
                "app.phrasematch.moderation.ContentAction",
                "app.phrasematch.moderation.ContentActionKind",
                "app.phrasematch.moderation.ReportDecisionKind",
                "app.phrasematch.moderation.ModerationTarget",
                "app.phrasematch.moderation.ModerationTargetType",
            ),
            // GH-164: storage's audit writer touches only the entry value it
            // is typed with. GH-351: the audit-write seam is gone — storage's
            // insertAuditEntry writes the AuditEntry the stores are typed
            // with, and nothing else in the audit tree may enter storage.
            ("storage" to "audit") to listOf(
                "app.phrasematch.audit.AuditEntry",
            ),
            // GH-164: the moderation service is typed with the identity
            // tree's accepted admin principal and the session principal it
            // wraps — the grant check and the session resolution stay the
            // identity tree's, and no other identity type enters moderation.
            ("moderation" to "identity") to listOf(
                "app.phrasematch.identity.AdminPrincipal",
                "app.phrasematch.identity.SessionPrincipal",
            ),
            // GH-164: the moderation tree is typed with the community tree's
            // stored proposal value alone — the submission service and its
            // seam never enter moderation. GH-165 extends it by exactly the
            // stored report value the report queue and decision verdicts
            // carry — the reporting service and its seam still never enter.
            ("moderation" to "community") to listOf(
                "app.phrasematch.community.Proposal",
                "app.phrasematch.community.Report",
            ),
        )

        private const val LIVE_PROVIDER_PACKAGE = "$ROOT_PACKAGE.provider.live"

        private const val HTTP_TREE = "http"
        private const val LOOKUP_TREE = "lookup"

        /**
         * The package tree a class belongs to, or null for names outside
         * the trees listed in [TREES].
         */
        private fun treeOf(fullName: String): String? = TREES.firstOrNull { tree ->
            val prefix = "$ROOT_PACKAGE.$tree"
            fullName == prefix || fullName.startsWith("$prefix.") || fullName.startsWith("$prefix\$")
        }

        /** True when [targetName] is [namedType] itself or one of its nested types. */
        private fun isNamedTypeOrNested(targetName: String, namedType: String): Boolean =
            targetName == namedType ||
                targetName.startsWith("$namedType\$") ||
                targetName.startsWith("$namedType.")

        /**
         * The dependency policy: whether [source] may depend directly on
         * [target]. Names use ArchUnit's fully qualified form; nested types
         * are matched with either `$` or `.` as the separator.
         */
        fun dependencyAllowed(source: JavaClass, target: JavaClass): Boolean =
            dependencyAllowed(source.fullName, target.fullName)

        /** Name-based core of the policy; kept separate so the policy itself is testable. */
        fun dependencyAllowed(sourceName: String, targetName: String): Boolean {
            val sourceTree = treeOf(sourceName) ?: return true // root composition: outside the matrix
            val targetTree = treeOf(targetName) ?: return true
            if (sourceTree == targetTree) return true
            // provider.live stays inaccessible to http and lookup, even though
            // both have edges towards the wider provider tree.
            if (sourceTree in setOf(HTTP_TREE, LOOKUP_TREE) &&
                (targetName == LIVE_PROVIDER_PACKAGE || targetName.startsWith("$LIVE_PROVIDER_PACKAGE."))
            ) {
                return false
            }
            if (targetTree !in (ALLOWED_CROSS_TREE_EDGES[sourceTree] ?: emptySet())) return false
            val restrictedTo = RESTRICTED_EDGES[sourceTree to targetTree] ?: return true
            return restrictedTo.any { isNamedTypeOrNested(targetName, it) }
        }

    }

    @Test
    fun productionPackagesRespectDependencies() {
        for (tree in TREES) {
            assertTrue(
                PRODUCTION_CLASSES.any {
                    it.packageName == "$ROOT_PACKAGE.$tree" || it.packageName.startsWith("$ROOT_PACKAGE.$tree.")
                },
                "the import found no production classes for package tree '$ROOT_PACKAGE.$tree'"
            )
        }
        val violations = PRODUCTION_CLASSES.flatMap { source ->
            source.directDependenciesFromSelf
                .map { it.targetClass }
                .filter { it.packageName == ROOT_PACKAGE || it.packageName.startsWith("$ROOT_PACKAGE.") }
                .filter { target -> !dependencyAllowed(source, target) }
                .map { "${source.fullName} -> ${it.fullName}" }
        }.sorted()
        assertEquals(
            emptyList<String>(),
            violations,
            "production classes depend across package trees outside the policy:\n" +
                violations.joinToString("\n")
        )
    }

    private data class Example(
        val description: String,
        val source: String,
        val target: String,
        val allowed: Boolean,
    )

    @Test
    fun dependencyPolicyExamples() {
        val examples = listOf(
            Example(
                "LookupService may depend on the CardStore interface",
                "app.phrasematch.lookup.LookupService",
                "app.phrasematch.storage.CardStore",
                allowed = true,
            ),
            Example(
                "LookupService may not depend on the JdbcCardStore implementation",
                "app.phrasematch.lookup.LookupService",
                "app.phrasematch.storage.JdbcCardStore",
                allowed = false,
            ),
            Example(
                "CardController may depend on the nested type CardEditOutcome.Stale",
                "app.phrasematch.http.CardController",
                "app.phrasematch.storage.CardEditOutcome\$Stale",
                allowed = true,
            ),
            Example(
                "CardController may not depend on the JdbcCardLibrary implementation",
                "app.phrasematch.http.CardController",
                "app.phrasematch.storage.JdbcCardLibrary",
                allowed = false,
            ),
            Example(
                "A lookup subpackage may not reach into provider.live",
                "app.phrasematch.lookup.pipeline.LookupStep",
                "app.phrasematch.provider.live.DraftConfig",
                allowed = false,
            ),
            Example(
                "provider.live may not depend on the CardStore interface",
                "app.phrasematch.provider.live.DraftConfig",
                "app.phrasematch.storage.CardStore",
                allowed = false,
            ),
            Example(
                "HealthController may not depend on the JdbcCardStore implementation: #309 added " +
                    "the CardStore port to http-to-storage, not a concrete store",
                "app.phrasematch.http.HealthController",
                "app.phrasematch.storage.JdbcCardStore",
                allowed = false,
            ),
            Example(
                "LookupJobController may depend on the rate-limit ledger seam and the verdict " +
                    "it answers with, which #309 added to the http-to-storage edge",
                "app.phrasematch.http.LookupJobController",
                "app.phrasematch.storage.RateLimitDecision",
                allowed = true,
            ),
            Example(
                "JooqLookupRateLimit may depend on the settings its ledger charges against: " +
                    "storage-to-lookup is restricted to the named seam and value types",
                "app.phrasematch.storage.JooqLookupRateLimit",
                "app.phrasematch.lookup.LookupRateLimitProperties",
                allowed = true,
            ),
            Example(
                "JooqLookupRateLimit may not depend on the lookup service it does not implement: " +
                    "storage-to-lookup stays restricted to the named seam and value types, and " +
                    "#309's ledger is typed with the rate-limit settings alone",
                "app.phrasematch.storage.JooqLookupRateLimit",
                "app.phrasematch.lookup.LookupService",
                allowed = false,
            ),
            Example(
                "provider.live may depend on domain",
                "app.phrasematch.provider.live.DraftConfig",
                "app.phrasematch.domain.LookupRequest",
                allowed = true,
            ),
            Example(
                "IdentityController may depend on the SessionService it routes to",
                "app.phrasematch.http.IdentityController",
                "app.phrasematch.identity.SessionService",
                allowed = true,
            ),
            Example(
                "JooqSessionStore may depend on the SessionStore interface it implements",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.SessionStore",
                allowed = true,
            ),
            Example(
                "JooqSessionStore may not depend on IssuedSession: storage-to-identity is " +
                    "restricted to SessionStore and StoredSession",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.IssuedSession",
                allowed = false,
            ),
            Example(
                "SessionService may not depend on the JooqSessionStore implementation",
                "app.phrasematch.identity.SessionService",
                "app.phrasematch.storage.JooqSessionStore",
                allowed = false,
            ),
            Example(
                "SessionService may not depend on an HTTP controller: identity's only " +
                    "outgoing cross-tree edge is towards domain",
                "app.phrasematch.identity.SessionService",
                "app.phrasematch.http.IdentityController",
                allowed = false,
            ),
            Example(
                "GH-156: UserPreferences may depend on the domain TargetLanguage it is typed with",
                "app.phrasematch.identity.UserPreferences",
                "app.phrasematch.domain.TargetLanguage",
                allowed = true,
            ),
            Example(
                "GH-156: JooqPrincipalDataStore may depend on the PrincipalDataStore seam " +
                    "and the identity value types it implements with",
                "app.phrasematch.storage.JooqPrincipalDataStore",
                "app.phrasematch.identity.UserPreferences",
                allowed = true,
            ),
            Example(
                "GH-156: JooqPrincipalDataStore may not depend on the SessionService it does " +
                    "not implement: storage-to-identity stays restricted to the named seam " +
                    "types",
                "app.phrasematch.storage.JooqPrincipalDataStore",
                "app.phrasematch.identity.SessionService",
                allowed = false,
            ),
            Example(
                "GH-156: PrincipalDataController may depend on the PrincipalDataStore seam " +
                    "it routes to",
                "app.phrasematch.http.PrincipalDataController",
                "app.phrasematch.identity.PrincipalDataStore",
                allowed = true,
            ),
            Example(
                "GH-159: JooqSessionStore may depend on the GoogleAccountStore seam it " +
                    "implements and the verified identity it is typed with",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.GoogleAccountStore",
                allowed = true,
            ),
            Example(
                "GH-159: JooqSessionStore may depend on VerifiedGoogleIdentity",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.VerifiedGoogleIdentity",
                allowed = true,
            ),
            Example(
                "GH-159: JooqSessionStore may depend on the GoogleTokenRejectedException its " +
                    "nonce check raises: the seam's own verdict, not a storage failure",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.GoogleTokenRejectedException",
                allowed = true,
            ),
            Example(
                "GH-159: JooqSessionStore may not depend on GoogleAccountExchange: " +
                    "storage-to-identity stays restricted to the named seam types",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.GoogleAccountExchange",
                allowed = false,
            ),
            Example(
                "GH-159: IdentityController may depend on the exchange service it routes to",
                "app.phrasematch.http.IdentityController",
                "app.phrasematch.identity.GoogleAccountExchange",
                allowed = true,
            ),
            Example(
                "GH-159: GoogleAccountExchange may not depend on the JooqSessionStore that " +
                    "implements its seam: identity's only outgoing cross-tree edge is towards domain",
                "app.phrasematch.identity.GoogleAccountExchange",
                "app.phrasematch.storage.JooqSessionStore",
                allowed = false,
            ),
            Example(
                "GH-171: JooqSessionStore may depend on the AccountDeletionStore seam it " +
                    "implements: the soft delete marks the account row and revokes the " +
                    "account's sessions in one transaction",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.AccountDeletionStore",
                allowed = true,
            ),
            Example(
                "GH-171: AccountDeletion may not depend on the JooqSessionStore that " +
                    "implements its seam: identity's only outgoing cross-tree edge is towards domain",
                "app.phrasematch.identity.AccountDeletion",
                "app.phrasematch.storage.JooqSessionStore",
                allowed = false,
            ),
            Example(
                "GH-171: AccountDeletionController may depend on the AccountDeletion " +
                    "service it routes to",
                "app.phrasematch.http.AccountDeletionController",
                "app.phrasematch.identity.AccountDeletion",
                allowed = true,
            ),
            Example(
                "GH-290: JooqSessionStore may depend on the AccountDeletionPendingException " +
                    "the exchange's recovery judgment raises: the seam's own verdict, " +
                    "like the GoogleTokenRejectedException beside it",
                "app.phrasematch.storage.JooqSessionStore",
                "app.phrasematch.identity.AccountDeletionPendingException",
                allowed = true,
            ),
            Example(
                "GH-153: JooqLookupJobStore may depend on the LookupJobStore seam it implements",
                "app.phrasematch.storage.JooqLookupJobStore",
                "app.phrasematch.lookup.LookupJobStore",
                allowed = true,
            ),
            Example(
                "GH-153: JooqLookupJobStore may depend on the nested result type " +
                    "SubmitJobResult\$Created its submit returns",
                "app.phrasematch.storage.JooqLookupJobStore",
                "app.phrasematch.lookup.SubmitJobResult\$Created",
                allowed = true,
            ),
            Example(
                "GH-153: JooqLookupJobStore may depend on the nested " +
                    "SubmitJobResult\$LookupInProgress its submit answers when the " +
                    "canonical key already holds a live job",
                "app.phrasematch.storage.JooqLookupJobStore",
                "app.phrasematch.lookup.SubmitJobResult\$LookupInProgress",
                allowed = true,
            ),
            Example(
                "GH-169: JooqLookupJobStore may depend on the JobWork its readAdmittedWork " +
                    "returns: the claimed row's own owner and submitted request, which " +
                    "claimNext does not hand the worker",
                "app.phrasematch.storage.JooqLookupJobStore",
                "app.phrasematch.lookup.JobWork",
                allowed = true,
            ),
            Example(
                "GH-153: JooqLookupJobStore may not depend on LookupService: storage-to-lookup " +
                    "stays restricted to the job-store seam and its values, so no worker " +
                    "scheduling or provider type enters storage through it",
                "app.phrasematch.storage.JooqLookupJobStore",
                "app.phrasematch.lookup.LookupService",
                allowed = false,
            ),
            Example(
                "GH-153: JooqLookupJobStore may not depend on LookupEventSink: the seam's five " +
                    "operations carry event values, never a sink a caller could push to",
                "app.phrasematch.storage.JooqLookupJobStore",
                "app.phrasematch.lookup.LookupEventSink",
                allowed = false,
            ),
            Example(
                "GH-153: LookupJobStore may depend on the LookupOwnerId its submit is typed " +
                    "with: the ticket's own typing, since §4 identifies these routes' callers " +
                    "by a device-token digest and nothing here maps one to the other",
                "app.phrasematch.lookup.LookupJobStore",
                "app.phrasematch.identity.LookupOwnerId",
                allowed = true,
            ),
            Example(
                "GH-153: LookupJobStore may not depend on SessionPrincipal: lookup-to-identity " +
                    "stays restricted to the owner identifier, so the job ledger never learns " +
                    "how a caller authenticated",
                "app.phrasematch.lookup.LookupJobStore",
                "app.phrasematch.identity.SessionPrincipal",
                allowed = false,
            ),
            Example(
                "GH-153: the identity tree still may not reach the lookup job seam: its only " +
                    "outgoing cross-tree edge is towards domain",
                "app.phrasematch.identity.SessionService",
                "app.phrasematch.lookup.LookupJobStore",
                allowed = false,
            ),
            Example(
                "GH-160: CommunityController may depend on the CommunityService it routes to",
                "app.phrasematch.http.CommunityController",
                "app.phrasematch.community.CommunityService",
                allowed = true,
            ),
            Example(
                "GH-160: CommunityService may depend on the SessionPrincipal its methods are typed with",
                "app.phrasematch.community.CommunityService",
                "app.phrasematch.identity.SessionPrincipal",
                allowed = true,
            ),
            Example(
                "GH-160: CommunityService may depend on the domain code-point rule its comment " +
                    "bound is counted with",
                "app.phrasematch.community.CommunityService",
                "app.phrasematch.domain.PhraseNormalization",
                allowed = true,
            ),
            Example(
                "GH-160: JooqCommunityStore may depend on the CommunityStore seam it implements " +
                    "and the values it is typed with",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.community.CommunityStore",
                allowed = true,
            ),
            Example(
                "GH-160: JooqCommunityStore may not depend on CommunityService: storage-to-community " +
                    "stays restricted to the seam and its values, so no verdict type enters storage",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.community.CommunityService",
                allowed = false,
            ),
            Example(
                "GH-160: CommunityService may not depend on the JooqCommunityStore that implements " +
                    "its seam: community's outgoing edges are towards domain and identity only",
                "app.phrasematch.community.CommunityService",
                "app.phrasematch.storage.JooqCommunityStore",
                allowed = false,
            ),
            Example(
                "GH-160: CommunityService may not depend on the CommunityController: community has " +
                    "no edge towards http, so the policy tree cannot route back into itself",
                "app.phrasematch.community.CommunityService",
                "app.phrasematch.http.CommunityController",
                allowed = false,
            ),
            Example(
                "GH-160: CommunityService may not depend on SessionService: community-to-identity " +
                    "stays restricted to the session principal, so the resolution stays the " +
                    "identity tree's",
                "app.phrasematch.community.CommunityService",
                "app.phrasematch.identity.SessionService",
                allowed = false,
            ),
            Example(
                "GH-161: ProposalController may depend on the ProposalService it routes to",
                "app.phrasematch.http.ProposalController",
                "app.phrasematch.community.ProposalService",
                allowed = true,
            ),
            Example(
                "GH-161: ProposalService may depend on the CommunityStore gate it reuses " +
                    "from #160: the account and terms checks are same-tree reads",
                "app.phrasematch.community.ProposalService",
                "app.phrasematch.community.CommunityStore",
                allowed = true,
            ),
            Example(
                "GH-161: JooqProposalStore may depend on the ProposalStore seam it implements " +
                    "and the values it is typed with",
                "app.phrasematch.storage.JooqProposalStore",
                "app.phrasematch.community.ProposalStore",
                allowed = true,
            ),
            Example(
                "GH-161: JooqProposalStore may depend on the nested result type " +
                    "SubmitProposalResult\$Created its submit answers",
                "app.phrasematch.storage.JooqProposalStore",
                "app.phrasematch.community.SubmitProposalResult\$Created",
                allowed = true,
            ),
            Example(
                "GH-161: JooqProposalStore may not depend on ProposalService: storage-to-community " +
                    "stays restricted to the seam and its values, so no verdict type enters storage",
                "app.phrasematch.storage.JooqProposalStore",
                "app.phrasematch.community.ProposalService",
                allowed = false,
            ),
            Example(
                "GH-161: ProposalService may not depend on the JooqProposalStore that implements " +
                    "its seam: community's outgoing edges are towards domain and identity only",
                "app.phrasematch.community.ProposalService",
                "app.phrasematch.storage.JooqProposalStore",
                allowed = false,
            ),
            Example(
                "GH-158: JooqJobResultCommit may depend on the JobResultCommit seam it implements",
                "app.phrasematch.storage.JooqJobResultCommit",
                "app.phrasematch.lookup.JobResultCommit",
                allowed = true,
            ),
            Example(
                "GH-158: JooqJobResultCommit may depend on the nested input value " +
                    "ValidatedLookupResult\$Completed its commit takes",
                "app.phrasematch.storage.JooqJobResultCommit",
                "app.phrasematch.lookup.ValidatedLookupResult\$Completed",
                allowed = true,
            ),
            Example(
                "GH-158: JooqJobResultCommit may depend on the nested verdict " +
                    "CommittedLookup\$ClaimLost its commit returns when the claim was lost",
                "app.phrasematch.storage.JooqJobResultCommit",
                "app.phrasematch.lookup.CommittedLookup\$ClaimLost",
                allowed = true,
            ),
            Example(
                "GH-158: JooqJobResultCommit may not depend on LookupResult: storage-to-lookup " +
                    "stays restricted to the two seams and their values, so the stream-side " +
                    "result a worker builds from a commit never enters storage",
                "app.phrasematch.storage.JooqJobResultCommit",
                "app.phrasematch.lookup.LookupResult",
                allowed = false,
            ),
            Example(
                "GH-158: JooqJobResultCommit may not depend on LookupMode: the commit stores the " +
                    "outcome it is handed and never consults the serving-mode configuration, so " +
                    "no lookup-tree type beyond the two seams and their values enters storage",
                "app.phrasematch.storage.JooqJobResultCommit",
                "app.phrasematch.lookup.LookupMode",
                allowed = false,
            ),
            Example(
                "GH-158: ValidatedLookupResult may depend on the GeneratedCard value a completed " +
                    "generation arrives as: lookup-to-storage already carries the card-store ports",
                "app.phrasematch.lookup.ValidatedLookupResult",
                "app.phrasematch.storage.GeneratedCard",
                allowed = true,
            ),
            Example(
                "GH-158: ValidatedLookupResult may not depend on JdbcCardStore: lookup-to-storage " +
                    "stays restricted to the two card ports, so no implementation reaches the " +
                    "seam's input values",
                "app.phrasematch.lookup.ValidatedLookupResult",
                "app.phrasematch.storage.JdbcCardStore",
                allowed = false,
            ),
            Example(
                "GH-162: CommunitySafetyController may depend on the ReportingService it routes to",
                "app.phrasematch.http.CommunitySafetyController",
                "app.phrasematch.community.ReportingService",
                allowed = true,
            ),
            Example(
                "GH-162: JooqCommunityStore may depend on the ReportingStore seam it implements " +
                    "and the target, reason, report and result values it is typed with",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.community.ReportingStore",
                allowed = true,
            ),
            Example(
                "GH-162: JooqCommunityStore may depend on the nested result type " +
                    "ReportResult\$Created its submit answers",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.community.ReportResult\$Created",
                allowed = true,
            ),
            Example(
                "GH-162: JooqCommunityStore may not depend on ReportingService: storage-to-community " +
                    "stays restricted to the seam and its values, so no verdict type enters storage",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.community.ReportingService",
                allowed = false,
            ),
            Example(
                "GH-162: ReportingService may not depend on the JooqCommunityStore that implements " +
                    "its seam: community's outgoing edges are towards domain and identity only",
                "app.phrasematch.community.ReportingService",
                "app.phrasematch.storage.JooqCommunityStore",
                allowed = false,
            ),
            Example(
                "GH-162: ReportingService may not depend on the CommunitySafetyController: community " +
                    "has no edge towards http, so the policy tree cannot route back into itself",
                "app.phrasematch.community.ReportingService",
                "app.phrasematch.http.CommunitySafetyController",
                allowed = false,
            ),
            Example(
                "GH-164: AdminProposalController may depend on the ProposalModerationService " +
                    "it routes to",
                "app.phrasematch.http.AdminProposalController",
                "app.phrasematch.moderation.ProposalModerationService",
                allowed = true,
            ),
            Example(
                "GH-164: ProposalModerationService may depend on the AdminPrincipal its " +
                    "methods are typed with, and on the SessionPrincipal it wraps — the " +
                    "audited actor is the accepted principal's id",
                "app.phrasematch.moderation.ProposalModerationService",
                "app.phrasematch.identity.AdminPrincipal",
                allowed = true,
            ),
            Example(
                "GH-164: ProposalModerationService may depend on the SessionPrincipal the " +
                    "accepted AdminPrincipal carries",
                "app.phrasematch.moderation.ProposalModerationService",
                "app.phrasematch.identity.SessionPrincipal",
                allowed = true,
            ),
            Example(
                "GH-164: ProposalModerationService may not depend on SessionService: " +
                    "moderation-to-identity stays restricted to the accepted admin principal, " +
                    "so the credential resolution stays the identity tree's",
                "app.phrasematch.moderation.ProposalModerationService",
                "app.phrasematch.identity.SessionService",
                allowed = false,
            ),
            Example(
                "GH-164: ProposalModerationService may not depend on the JooqAuditStore that " +
                    "implements its seam: moderation's outgoing edges are towards identity " +
                    "and community only",
                "app.phrasematch.moderation.ProposalModerationService",
                "app.phrasematch.storage.JooqAuditStore",
                allowed = false,
            ),
            Example(
                "GH-164: JooqAuditStore may depend on the ProposalModerationStore seam it " +
                    "implements and the AuditEntry value it is typed with",
                "app.phrasematch.storage.JooqAuditStore",
                "app.phrasematch.audit.AuditEntry",
                allowed = true,
            ),
            Example(
                "GH-164: JooqAuditStore may not depend on ProposalModerationService: " +
                    "storage-to-moderation stays restricted to the seam and its values, so no " +
                    "route verdict type enters storage",
                "app.phrasematch.storage.JooqAuditStore",
                "app.phrasematch.moderation.ProposalModerationService",
                allowed = false,
            ),
            Example(
                "GH-164: JooqAuditStore may not depend on ModerationResult: the route verdict " +
                    "is the service's, and storage answers the store's own outcomes",
                "app.phrasematch.storage.JooqAuditStore",
                "app.phrasematch.moderation.ModerationResult",
                allowed = false,
            ),
            Example(
                "GH-164: the audit tree may not depend on the community proposal value: " +
                    "audit's outgoing cross-tree edges are none at all",
                "app.phrasematch.audit.AuditEntry",
                "app.phrasematch.community.Proposal",
                allowed = false,
            ),
            Example(
                "GH-166: GenerationPipeline may depend on the KnowledgeGenerationProvider port " +
                    "the durable path generates through",
                "app.phrasematch.lookup.GenerationPipeline",
                "app.phrasematch.provider.KnowledgeGenerationProvider",
                allowed = true,
            ),
            Example(
                "GH-166: GenerationPipeline may not depend on the FixtureKnowledgeGenerationProvider " +
                    "implementation: lookup-to-provider stays restricted to the named port and its " +
                    "request, result and failure values",
                "app.phrasematch.lookup.GenerationPipeline",
                "app.phrasematch.provider.FixtureKnowledgeGenerationProvider",
                allowed = false,
            ),
            Example(
                "GH-169: LookupWorkerConfiguration may depend on the KnowledgeProviderConfiguration " +
                    "whose live selection rule the worker's own startup guard reuses: the settings " +
                    "document, not a provider implementation",
                "app.phrasematch.lookup.LookupWorkerConfiguration",
                "app.phrasematch.provider.KnowledgeProviderConfiguration",
                allowed = true,
            ),
            Example(
                "GH-169: LookupWorkerConfiguration may not depend on LiveKnowledgeGenerationProvider: " +
                    "the guard reads which adapter the settings select, it does not build one",
                "app.phrasematch.lookup.LookupWorkerConfiguration",
                "app.phrasematch.provider.LiveKnowledgeGenerationProvider",
                allowed = false,
            ),
            Example(
                "GH-165: AdminReportController may depend on the ContentModerationService " +
                    "it routes to",
                "app.phrasematch.http.AdminReportController",
                "app.phrasematch.moderation.ContentModerationService",
                allowed = true,
            ),
            Example(
                "GH-165: JooqCommunityStore may depend on the ReportModerationStore and " +
                    "CommentModerationStore seams it implements and the values it is typed with",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.moderation.ReportDecisionCommand",
                allowed = true,
            ),
            Example(
                "GH-165: JooqKnowledgeStore may depend on the SenseModerationStore seam it implements",
                "app.phrasematch.storage.JooqKnowledgeStore",
                "app.phrasematch.moderation.SenseModerationCommand",
                allowed = true,
            ),
            Example(
                "GH-165: JooqCommunityStore may not depend on ContentModerationService: " +
                    "storage-to-moderation stays restricted to the seams and their values, so no " +
                    "route verdict type enters storage",
                "app.phrasematch.storage.JooqCommunityStore",
                "app.phrasematch.moderation.ContentModerationService",
                allowed = false,
            ),
            Example(
                "GH-165: ContentModerationService may depend on the stored Report value its " +
                    "queue and verdicts carry",
                "app.phrasematch.moderation.ContentModerationService",
                "app.phrasematch.community.Report",
                allowed = true,
            ),
            Example(
                "GH-165: ContentModerationService may not depend on ReportingService: the " +
                    "reporting submission service never enters moderation, so moderation-to-community " +
                    "stays restricted to the stored values",
                "app.phrasematch.moderation.ContentModerationService",
                "app.phrasematch.community.ReportingService",
                allowed = false,
            ),
            Example(
                "GH-165: ContentModerationService may depend on the domain code-point rule its " +
                    "edit bounds are counted with",
                "app.phrasematch.moderation.ContentModerationService",
                "app.phrasematch.domain.PhraseNormalization",
                allowed = true,
            ),
            Example(
                "GH-165: the audit tree may not depend on the moderation target types: " +
                    "audit's outgoing cross-tree edges are still none at all",
                "app.phrasematch.audit.AuditEntry",
                "app.phrasematch.moderation.ModerationTarget",
                allowed = false,
            ),
            Example(
                "GH-352: KnowledgeController may depend on the StoredLookupService it routes to",
                "app.phrasematch.http.KnowledgeController",
                "app.phrasematch.knowledge.StoredLookupService",
                allowed = true,
            ),
            Example(
                "GH-352: JooqKnowledgeStore may depend on the StoredLookupPort seam it implements",
                "app.phrasematch.storage.JooqKnowledgeStore",
                "app.phrasematch.knowledge.StoredLookupPort",
                allowed = true,
            ),
            Example(
                "GH-352: StoredLookupService may not depend on the JooqKnowledgeStore that " +
                    "implements its port: knowledge's only outgoing cross-tree edge is towards domain",
                "app.phrasematch.knowledge.StoredLookupService",
                "app.phrasematch.storage.JooqKnowledgeStore",
                allowed = false,
            ),
            Example(
                "GH-352: FixtureEmbeddingProvider may depend on the EmbeddingVector value its " +
                    "port's result is typed with",
                "app.phrasematch.provider.FixtureEmbeddingProvider",
                "app.phrasematch.knowledge.EmbeddingVector",
                allowed = true,
            ),
            Example(
                "GH-352: FixtureEmbeddingProvider may not depend on the StoredLookupPort: " +
                    "provider-to-knowledge stays restricted to the embedding value, so no " +
                    "lookup or seed type enters provider through it",
                "app.phrasematch.provider.FixtureEmbeddingProvider",
                "app.phrasematch.knowledge.StoredLookupPort",
                allowed = false,
            ),
        )
        for (example in examples) {
            assertEquals(
                example.allowed,
                dependencyAllowed(example.source, example.target),
                example.description
            )
        }
    }
}
