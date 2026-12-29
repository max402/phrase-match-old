package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.PrincipalDataStore
import app.phrasematch.identity.SessionService
import app.phrasematch.storage.CardLibrary
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.SeedCards
import app.phrasematch.storage.forPostgres
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * T-009's HTTP suite: the §4 envelope and ETag contract of
 * `GET/PUT /cards/{id}` and the account-scoped `GET /history`, exercised
 * through the real Spring MVC stack — the controllers, the scoped
 * [ApiErrorHandler] advice, and the production store against a Testcontainers
 * PostgreSQL, with the same fresh-seeded-baseline reset T-005's suite uses.
 *
 * GH-289 moved the history read onto the account-scoped
 * `GET /api/v1/history`, so every history case here signs an account in the
 * way the sign-in exchange leaves it (a `google_accounts` row plus a current
 * session row) and presents its credential: the wire contract under test —
 * decimal-string ids, cursor paging, the default limit, the malformed-input
 * refusals — is unchanged by the move.
 *
 * Every error assertion reads the actual body: the §4 envelope is exactly
 * `{code, message, retryable}` with the code's own status and retry
 * behavior, and no SQL or driver text reaches the user.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CardHistoryControllerTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var cardController: CardController

    @Autowired private lateinit var cards: CardLibrary

    @Autowired private lateinit var store: CardStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var seedCards: SeedCards

    @Autowired private lateinit var data: PrincipalDataStore

    /** This instance's signed-in account, created with the baseline reset. */
    private lateinit var accountCredential: String

    private lateinit var accountOwner: LookupOwnerId

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432
        private const val SEED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

        /** §4's cap on request bodies, mirrored for the boundary tests. */
        private const val BODY_CAP = 32 * 1024

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)
            .withDatabaseName("phrasematch")
            .withUsername("phrasematch")
            .withPassword("phrasematch")

        @JvmStatic
        @DynamicPropertySource
        fun datasourceProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") {
                "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
            }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
        }
    }

    @BeforeEach
    fun resetToSeededState() {
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
        val (principalId, credential) = createAccountSession("chct-${UUID.randomUUID()}")
        accountCredential = credential
        accountOwner = LookupOwnerId(principalId)
    }

    /**
     * One account session written the way the sign-in exchange leaves it: a
     * `google_accounts` row for a fresh principal and a current
     * `anonymous_sessions` row naming that principal, so the history route's
     * account check answers for it.
     */
    private fun createAccountSession(scenario: String): Pair<UUID, String> {
        val principalId = UUID.randomUUID()
        val credential = SessionService.newCredential()
        jdbc.update(
            "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
            principalId,
            "$scenario-subject",
            "$scenario@example.invalid",
        )
        jdbc.update(
            "INSERT INTO anonymous_sessions (id, principal_id, credential_verifier, created_at, expires_at) " +
                "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day')",
            UUID.randomUUID(),
            principalId,
            SessionService.verifierOf(credential),
        )
        return principalId to credential
    }

    // --- GET /cards/{id} ---------------------------------------------------------------

    @Test
    fun `GET card returns the persisted card with its strong ETag`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))

        val result = mockMvc.perform(get("/api/v1/cards/${card.id}"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("ETag", "\"1\""))
            .andReturn()

        val document = DomainJson.readDocument(result.response.contentAsString)
        assertEquals(
            setOf("id", "revision", "updatedAt", "provenance", "content"),
            document.fieldNames().asSequence().toSet(),
            "the wire Card is exactly §3's envelope",
        )
        assertEquals(card.id.toString(), document.get("id").asText())
        assertEquals(1, document.get("revision").asInt())
        assertEquals(app.phrasematch.domain.CanonicalUtc.format(card.updatedAt), document.get("updatedAt").asText())
        assertEquals("seed", document.get("provenance").get("origin").asText())
        assertEquals(fixtureDocument(SEED_FIXTURE), document.get("content")) {
            "the persisted content round-trips unchanged (jsonb value identity)"
        }
    }

    @Test
    fun `GET card for an unknown id answers the not_found envelope`() {
        val response = mockMvc.perform(get("/api/v1/cards/${UUID.randomUUID()}"))
            .andExpect(status().isNotFound)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn().response
        val envelope = assertEnvelope(response, "not_found", 404, retryable = false)
        assertTrue(envelope.get("message").asText().contains("id"), "the message should name what is missing: ${envelope.get("message").asText()}")
    }

    @Test
    fun `GET card with a malformed id answers the invalid_request envelope`() {
        val response = mockMvc.perform(get("/api/v1/cards/not-a-uuid"))
            .andExpect(status().isBadRequest)
            .andReturn().response
        assertEnvelope(response, "invalid_request", 400, retryable = false)
    }

    // --- PUT /cards/{id} -------------------------------------------------------------

    @Test
    fun `PUT applies a valid correction, increments the revision, and preserves provenance and source`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))
        val edited = contentWithMeaning(SEED_FIXTURE, "A user's corrected meaning after review.")

        val result = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(edited)),
        )
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("ETag", "\"2\""))
            .andReturn()

        val document = DomainJson.readDocument(result.response.contentAsString)
        assertEquals(card.id.toString(), document.get("id").asText())
        assertEquals(2, document.get("revision").asInt())
        assertEquals("seed", document.get("provenance").get("origin").asText()) { "a save retains provenance (§3)" }
        assertEquals(content.source.phrase, document.get("content").get("source").get("phrase").asText()) {
            "a save keeps the stored source verbatim (§3)"
        }
        assertEquals("A user's corrected meaning after review.", document.get("content").get("meaning").asText())

        // The updated card is what a subsequent read returns.
        val reread = mockMvc.perform(get("/api/v1/cards/${card.id}"))
            .andExpect(status().isOk)
            .andExpect(header().string("ETag", "\"2\""))
            .andReturn()
        val rereadDocument = DomainJson.readDocument(reread.response.contentAsString)
        assertEquals(document, rereadDocument)
    }

    @Test
    fun `PUT without If-Match answers 428 precondition_required`() {
        val card = seedCard()
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andReturn().response
        assertEnvelope(response, "precondition_required", 428, retryable = false)
    }

    @Test
    fun `PUT without If-Match answers 428 even when the body is empty`() {
        // The absent-precondition verdict is reached before the body is bound
        // or read: an empty JSON PUT without the header is a 428, not a 400
        // from body binding (review round 1).
        val card = seedCard()
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .contentType(MediaType.APPLICATION_JSON)
                .content(""),
        )
            .andReturn().response
        assertEnvelope(response, "precondition_required", 428, retryable = false)
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision)
    }

    @Test
    fun `PUT with a malformed precondition answers 400 invalid_request`() {
        val card = seedCard()
        val body = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))
        // Zero-padded and zero revisions are rejected: GET emits one quoted,
        // unpadded, positive decimal, and "01" is not what it emitted for 1
        // (review round 1).
        val malformed = listOf("W/\"1\"", "1", "\"abc\"", "*", "\"1\", \"2\"", "\"\"", " \"1\" ", "\"01\"", "\"0\"", "\"0000000000000000000000001\"")
        for (header in malformed) {
            val response = mockMvc.perform(
                put("/api/v1/cards/${card.id}")
                    .header("If-Match", header)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body),
            )
                .andExpect(status().isBadRequest)
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "If-Match: $header" }
        }
    }

    @Test
    fun `PUT with a stale revision answers 412 stale_revision and leaves the winner stored`() {
        val card = seedCard()
        val winner = contentWithMeaning(SEED_FIXTURE, "The first writer's corrected meaning.")
        val loser = contentWithMeaning(SEED_FIXTURE, "The second writer's corrected meaning.")

        mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(winner)),
        ).andExpect(status().isOk)

        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(loser)),
        )
            .andReturn().response
        val envelope = assertEnvelope(response, "stale_revision", 412, retryable = false)
        assertTrue(envelope.get("message").asText().contains("2"), "the message names the revision to reload: ${envelope.get("message").asText()}")

        // The winner is stored, untouched by the stale attempt.
        val stored = checkNotNull(cards.findCardById(card.id))
        assertEquals(2L, stored.revision)
        assertEquals("The first writer's corrected meaning.", stored.content.meaning)
    }

    @Test
    fun `PUT with the widest Long revision against an ordinary card answers 412 and changes nothing`() {
        // The increment is computed only after the revision comparison: an
        // expected revision of Long.MAX_VALUE against a revision-1 card is a
        // stale revision, not an overflow that throws before the comparison
        // (review round 1, JdbcCardLibrary).
        val card = seedCard()
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"9223372036854775807\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andReturn().response
        val envelope = assertEnvelope(response, "stale_revision", 412, retryable = false)
        assertTrue(envelope.get("message").asText().contains("9223372036854775807")) {
            "the message names the precondition it compared against: ${envelope.get("message").asText()}"
        }

        val stored = checkNotNull(cards.findCardById(card.id))
        assertEquals(1L, stored.revision) { "the card is unchanged" }
        assertEquals(contentOf(SEED_FIXTURE).meaning, stored.content.meaning) { "the stored content is unchanged" }
    }

    @Test
    fun `PUT to a missing id answers 404 not_found even with a valid precondition`() {
        val response = mockMvc.perform(
            put("/api/v1/cards/${UUID.randomUUID()}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andExpect(status().isNotFound)
            .andReturn().response
        assertEnvelope(response, "not_found", 404, retryable = false)
    }

    @Test
    fun `PUT with content that violates the contract answers 400 invalid_request`() {
        val card = seedCard()

        // A schema violation: meaning above the 400-character note limit.
        val tooLong = contentWithMeaning(SEED_FIXTURE, "д. ".repeat(300))
        val schemaResponse = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(tooLong)),
        )
            .andExpect(status().isBadRequest)
            .andReturn().response
        assertEnvelope(schemaResponse, "invalid_request", 400, retryable = false)

        // A verbatim-source violation: valid content, re-spelled phrase (§3).
        val document = fixtureDocument(SEED_FIXTURE) as ObjectNode
        (document.get("source") as ObjectNode).put("phrase", "закручивание гаек")
        val sourceResponse = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.readDocument(DomainJson.mapper.writeValueAsString(document)).toString()),
        )
            .andExpect(status().isBadRequest)
            .andReturn().response
        val envelope = assertEnvelope(sourceResponse, "invalid_request", 400, retryable = false)
        assertTrue(envelope.get("message").asText().contains("source"), "the message should name the violated rule: ${envelope.get("message").asText()}")

        // Neither attempt moved the card.
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision)
    }

    @Test
    fun `PUT with a malformed JSON body answers 400 invalid_request`() {
        val card = seedCard()
        for (body in listOf("{not json", "", DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)).removeSuffix("}") + ", \"extra\": 1}")) {
            val response = mockMvc.perform(
                put("/api/v1/cards/${card.id}")
                    .header("If-Match", "\"1\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body),
            )
                .andExpect(status().isBadRequest)
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "body: ${body.take(40)}" }
        }
    }

    @Test
    fun `PUT with a wrong or wildcard media type answers 415 unsupported_media_type`() {
        val card = seedCard()
        val body = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))
        // Only a concrete JSON media type is accepted: a foreign type, and a
        // wildcard that merely *might* be JSON, are both unsupported
        // (review round 1) — including a wildcard inside the structured
        // `+json` suffix, `application/*+json` (review round 2).
        for (type in listOf("text/plain", "*/*", "application/*", "application/*+json")) {
            val response = mockMvc.perform(
                put("/api/v1/cards/${card.id}")
                    .header("If-Match", "\"1\"")
                    .contentType(type)
                    .content(body),
            )
                .andReturn().response
            assertEnvelope(response, "unsupported_media_type", 415, retryable = false) { "Content-Type: $type" }
        }
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision) { "no attempt applied" }
    }

    @Test
    fun `PUT with a structured plus-json media type applies`() {
        val card = seedCard()
        mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType("application/vnd.phrasematch.card+json")
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andExpect(status().isOk)
            .andExpect(header().string("ETag", "\"2\""))
    }

    @Test
    fun `PUT above the 32 KiB body cap answers 413 payload_too_large`() {
        val card = seedCard()
        val padded = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)) + " ".repeat(32 * 1024)
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(padded),
        )
            .andReturn().response
        assertEnvelope(response, "payload_too_large", 413, retryable = false)
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision) { "the oversized body was never applied" }
    }

    @Test
    fun `PUT at exactly the 32 KiB byte boundary applies and one byte above answers 413`() {
        // The cap is on raw bytes (§4: "cap request bodies at 32 KiB before
        // decoding"): exactly BODY_CAP bytes is within it, one byte more is
        // not — measured on the wire bytes, not on characters or on the
        // decoded string.
        val card = seedCard()
        val base = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)).toByteArray(Charsets.UTF_8)
        assertTrue(base.size <= BODY_CAP)
        val exact = base + " ".repeat(BODY_CAP - base.size).toByteArray(Charsets.UTF_8)
        assertEquals(BODY_CAP, exact.size)

        // One byte over first, while the card is still at revision 1: 413 and
        // nothing applied.
        val oversized = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(exact + " ".toByteArray()),
        )
            .andReturn().response
        assertEnvelope(oversized, "payload_too_large", 413, retryable = false)
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision)

        // Exactly at the cap: applies.
        val result = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(exact),
        )
            .andExpect(status().isOk)
            .andExpect(header().string("ETag", "\"2\""))
            .andReturn()
        assertEquals(2, DomainJson.readDocument(result.response.contentAsString).get("revision").asInt())
    }

    @Test
    fun `PUT caps an oversized body even when no Content-Length is declared`() {
        // The chunked case: a request that declares no content length at all
        // must still be capped, from the bounded read rather than the header
        // (review round 1). The controller is invoked directly with a request
        // whose length reporting says "unknown", which MockMvc's builder
        // cannot express.
        val card = seedCard()
        val oversized =
            (DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)) + " ".repeat(33 * 1024))
                .toByteArray(Charsets.UTF_8)
        val request = object : MockHttpServletRequest("PUT", "/api/v1/cards/${card.id}") {
            override fun getContentLengthLong(): Long = -1
            override fun getContentLength(): Int = -1
        }
        request.addHeader("If-Match", "\"1\"")
        request.addHeader("Content-Type", "application/json")
        request.addHeader("Transfer-Encoding", "chunked")
        request.setContent(oversized)

        val failure = assertThrows(ApiException::class.java) {
            cardController.putCard(card.id, "application/json", "\"1\"", request)
        }
        assertEquals(ApiErrorCode.PAYLOAD_TOO_LARGE, failure.code)
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision) { "the oversized body was never applied" }
    }

    @Test
    fun `PUT with invalid UTF-8 bytes answers 400 invalid_request`() {
        // A malformed byte sequence is refused before decoding can smuggle a
        // replacement character into a stored document (review round 1).
        val card = seedCard()
        val base = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)).toByteArray(Charsets.UTF_8)
        // A truncated two-byte sequence: 0xC3 expects a continuation byte and
        // hits end of input instead.
        val broken = base + byteArrayOf(0xC3.toByte())
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(broken),
        )
            .andReturn().response
        val envelope = assertEnvelope(response, "invalid_request", 400, retryable = false)
        assertTrue(envelope.get("message").asText().contains("UTF-8")) {
            "the message names the encoding failure: ${envelope.get("message").asText()}"
        }
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision) { "the invalid body was never applied" }
    }

    @Test
    fun `two writers on one revision - one succeeds, one goes stale, and history resolves to the winner`() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        val card = checkNotNull(store.findCard(key))
        val lookedUpAt = Instant.parse("2026-12-11T19:00:00Z")
        data.recordLookup(accountOwner, card.id, content.source.phrase, SourceLanguage.RU, lookedUpAt)

        val first = contentWithMeaning(SEED_FIXTURE, "The winning writer's corrected meaning.")
        val second = contentWithMeaning(SEED_FIXTURE, "The losing writer's corrected meaning.")

        // The two PUTs are released together, not sent sequentially: the race
        // the acceptance criteria describe happens between two in-flight
        // transactions, and the CAS is what must settle it (review round 1).
        val responses = runConcurrently(
            listOf(
                Callable {
                    mockMvc.perform(
                        put("/api/v1/cards/${card.id}")
                            .header("If-Match", "\"1\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(DomainJson.mapper.writeValueAsString(first)),
                    ).andReturn().response
                },
                Callable {
                    mockMvc.perform(
                        put("/api/v1/cards/${card.id}")
                            .header("If-Match", "\"1\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(DomainJson.mapper.writeValueAsString(second)),
                    ).andReturn().response
                },
            ),
        )

        val winners = responses.filter { it.status == 200 }
        val stale = responses.filter { it.status == 412 }
        assertEquals(1, winners.size, "exactly one simultaneous writer wins, got ${responses.map { it.status }}")
        assertEquals(1, stale.size, "exactly one simultaneous writer goes stale, got ${responses.map { it.status }}")
        assertEquals("\"2\"", winners.single().getHeader("ETag"))
        assertEnvelope(stale.single(), "stale_revision", 412, retryable = false)

        // The history entry resolves to the winner's card, and the card it
        // resolves to is exactly what the winner wrote. Which writer wins a
        // simultaneous race is not predetermined — the contract is that the
        // stored card is one of the two contents and history resolves to it.
        val historyResponse = mockMvc.perform(historyRequest())
            .andExpect(status().isOk)
            .andReturn().response
        val page = DomainJson.readDocument(historyResponse.contentAsString)
        assertEquals(1, page.get("items").size())
        val item = page.get("items").get(0)
        assertEquals(card.id.toString(), item.get("cardId").asText())
        val resolved = DomainJson.readDocument(
            mockMvc.perform(get("/api/v1/cards/${item.get("cardId").asText()}"))
                .andExpect(status().isOk)
                .andReturn().response.contentAsString,
        )
        // The successful PUT's own response body is exactly the card that
        // history resolves to, not merely an equivalent one (review round 2).
        assertEquals(resolved, DomainJson.readDocument(winners.single().contentAsString)) {
            "the winner's PUT response body is the card history resolves to"
        }
        val stored = checkNotNull(cards.findCardById(card.id))
        assertTrue(
            stored.content.meaning == "The winning writer's corrected meaning." ||
                stored.content.meaning == "The losing writer's corrected meaning.",
            "the stored card is one of the two writers' content: ${stored.content.meaning}",
        )
        assertEquals(stored.content.meaning, resolved.get("content").get("meaning").asText()) {
            "history resolves to the winner's card, which is what the winner wrote"
        }
        assertEquals(2, resolved.get("revision").asInt())
        assertEquals(2L, stored.revision)
    }

    private fun runConcurrently(calls: List<Callable<MockHttpServletResponse>>): List<MockHttpServletResponse> {
        val executor: ExecutorService = Executors.newFixedThreadPool(calls.size)
        try {
            val gate = CountDownLatch(1)
            val futures = calls.map { call ->
                executor.submit(Callable {
                    gate.await(10, TimeUnit.SECONDS)
                    call.call()
                })
            }
            gate.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    // --- GET /history -----------------------------------------------------------------

    @Test
    fun `GET history returns recorded submissions newest first with decimal-string ids and an explicit null cursor`() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        val card = checkNotNull(store.findCard(key))
        val firstAt = Instant.parse("2026-12-11T19:30:00.123456Z")
        val secondAt = Instant.parse("2026-12-11T19:31:00.654321Z")
        data.recordLookup(accountOwner, card.id, content.source.phrase, SourceLanguage.RU, firstAt)
        data.recordLookup(accountOwner, card.id, "  ЗАКРУЧИВАНИЕ  ГАЕК ", SourceLanguage.RU, secondAt)

        val result = mockMvc.perform(historyRequest())
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn()
        val page = DomainJson.readDocument(result.response.contentAsString)

        assertEquals(setOf("items", "nextBefore"), page.fieldNames().asSequence().toSet())
        assertTrue(page.get("nextBefore").isNull) { "a single page ends with an explicit nextBefore: null (§4)" }
        assertEquals(2, page.get("items").size())
        assertEquals(
            setOf("id", "cardId", "phrase", "sourceLanguage", "lookedUpAt", "outcome"),
            page.get("items").get(0).fieldNames().asSequence().toSet(),
        )
        // Newest first, ids as decimal strings (§4's bigint rule).
        val newest = page.get("items").get(0)
        val oldest = page.get("items").get(1)
        assertEquals(2, newest.get("id").asInt())
        assertEquals(1, oldest.get("id").asInt())
        assertTrue(newest.get("id").isTextual && oldest.get("id").isTextual) { "ids are JSON strings, not numbers" }
        assertEquals("  ЗАКРУЧИВАНИЕ  ГАЕК ", newest.get("phrase").asText()) { "history keeps the submitted spelling (§3)" }
        assertEquals(content.source.phrase, oldest.get("phrase").asText())
        assertEquals("ru", newest.get("sourceLanguage").asText())
        assertEquals(card.id.toString(), newest.get("cardId").asText())
        assertEquals(app.phrasematch.domain.CanonicalUtc.format(secondAt), newest.get("lookedUpAt").asText())
        assertEquals(app.phrasematch.domain.CanonicalUtc.format(firstAt), oldest.get("lookedUpAt").asText())
    }

    @Test
    fun `GET history pages with limit and before and ends at nextBefore null`() {
        recordFiveLookups()

        val firstPage = historyPage(null, "2")
        assertEquals(listOf("5", "4"), firstPage.get("items").map { it.get("id").asText() })
        assertEquals("4", firstPage.get("nextBefore").asText()) { "the cursor is the last item's id as a decimal string" }

        val secondPage = historyPage("4", "2")
        assertEquals(listOf("3", "2"), secondPage.get("items").map { it.get("id").asText() })
        assertEquals("2", secondPage.get("nextBefore").asText())

        val lastPage = historyPage("2", "2")
        assertEquals(listOf("1"), lastPage.get("items").map { it.get("id").asText() })
        assertTrue(lastPage.get("nextBefore").isNull) { "the final page carries nextBefore: null (§4)" }

        // A cursor past the end is an empty final page.
        val beyond = historyPage("1", "1")
        assertEquals(0, beyond.get("items").size())
        assertTrue(beyond.get("nextBefore").isNull)
    }

    @Test
    fun `GET history with the default limit returns twenty items and a cursor when more exist`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))
        for (index in 1..21) {
            data.recordLookup(accountOwner, card.id, "поиск $index", SourceLanguage.RU, Instant.parse("2026-12-11T20:00:00Z").plusSeconds(index.toLong()))
        }

        val page = historyPage(null, null)
        assertEquals(20, page.get("items").size()) { "the default limit is 20 (§4)" }
        assertEquals("21", page.get("items").get(0).get("id").asText())
        assertEquals("2", page.get("items").get(19).get("id").asText())
        assertEquals("2", page.get("nextBefore").asText()) { "one row remains beyond the page" }

        val rest = historyPage("2", null)
        assertEquals(listOf("1"), rest.get("items").map { it.get("id").asText() })
        assertTrue(rest.get("nextBefore").isNull)
    }

    @Test
    fun `GET history with a malformed or out-of-range limit answers 400 invalid_request`() {
        for (limit in listOf("0", "101", "abc", "2.5", "-1", "", "99999999999999999999")) {
            val response = mockMvc.perform(historyRequest().param("limit", limit))
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "limit=$limit" }
        }
    }

    @Test
    fun `GET history with a malformed before answers 400 invalid_request`() {
        for (before in listOf("abc", "1.5", "-1", "0x2")) {
            val response = mockMvc.perform(historyRequest().param("before", before))
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "before=$before" }
        }
    }

    @Test
    fun `GET history without an account credential answers 401 unauthorized`() {
        // GH-289's account-only rule on the same route: a headerless read and
        // one whose credential resolves to an anonymous installation are the
        // same refusal, and neither reaches a row.
        val headerless = mockMvc.perform(get("/api/v1/history")).andReturn().response
        assertEnvelope(headerless, "unauthorized", 401, retryable = false)

        val installation = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO anonymous_sessions (id, principal_id, credential_verifier, created_at, expires_at) " +
                "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day')",
            UUID.randomUUID(),
            installation,
            SessionService.verifierOf("chct-anonymous-credential"),
        )
        val anonymous = mockMvc.perform(
            get("/api/v1/history").header("Authorization", "Bearer chct-anonymous-credential"),
        ).andReturn().response
        assertEnvelope(anonymous, "unauthorized", 401, retryable = false)
    }

    @Test
    fun `GET history keeps ids above the JavaScript safe integer exact in the response and the before cursor`() {
        // 2^53 + 1 and 2^53 + 3: past Number.MAX_SAFE_INTEGER, where a double
        // would round both to 9007199254740992. The ids and the cursor must
        // arrive as the exact decimal strings §4 promises (review round 1).
        val card = seedCard()
        insertHistoryRow(9007199254740993L, card.id, "поиск выше безопасного предела")
        insertHistoryRow(9007199254740995L, card.id, "ещё один выше безопасного предела")

        val page = historyPage(null, "1")
        val newest = page.get("items").get(0)
        assertTrue(newest.get("id").isTextual) { "ids are JSON strings, not numbers" }
        assertEquals("9007199254740995", newest.get("id").asText())
        val cursor = page.get("nextBefore")
        assertTrue(cursor.isTextual) { "the cursor is a JSON string, not a number" }
        assertEquals("9007199254740995", cursor.asText()) {
            "the cursor is the last returned id, exact to the digit; a float round-trip would answer 9007199254740996"
        }
        assertNotEquals("9007199254740996", cursor.asText()) { "the cursor is not the JavaScript-rounded value" }

        // The exact big cursor pages exclusively to the other big row.
        val rest = historyPage("9007199254740995", "1")
        assertEquals(listOf("9007199254740993"), rest.get("items").map { it.get("id").asText() })
        assertTrue(rest.get("nextBefore").isNull)
    }

    // --- helpers ------------------------------------------------------------------------

    private fun insertHistoryRow(id: Long, cardId: UUID, phrase: String) {
        // lookup_history.id is GENERATED ALWAYS AS IDENTITY: OVERRIDING
        // SYSTEM VALUE is what lets a test place a row at an exact id, and
        // the row carries the instance's account so the owner predicate of
        // the account-scoped read selects it.
        jdbc.update(
            "INSERT INTO lookup_history " +
                "(id, card_id, phrase, source_language, looked_up_at, principal_id) " +
                "OVERRIDING SYSTEM VALUE VALUES (?, ?, ?, 'ru', ?::timestamptz, ?::uuid)",
            id,
            cardId,
            phrase,
            Instant.parse("2026-12-11T21:00:00Z").forPostgres(),
            accountOwner.value,
        )
    }

    private fun seedCard() =
        checkNotNull(store.findCard(keyOf(contentOf(SEED_FIXTURE)))) { "the seed fixture must be stored" }

    private fun recordFiveLookups() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))
        for (index in 1..5) {
            data.recordLookup(accountOwner, card.id, "поиск $index", SourceLanguage.RU, Instant.parse("2026-12-11T19:30:00Z").plusSeconds(index * 60L))
        }
    }

    /** The history route with the instance's account credential attached. */
    private fun historyRequest() =
        get("/api/v1/history").header("Authorization", "Bearer $accountCredential")

    private fun historyPage(before: String?, limit: String?): JsonNode {
        val request = historyRequest()
        if (limit != null) request.param("limit", limit)
        if (before != null) request.param("before", before)
        val result = mockMvc.perform(request)
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn()
        return DomainJson.readDocument(result.response.contentAsString)
    }

    /** Asserts the §4 envelope: exactly {code,message,retryable} with the code's status. */
    private fun assertEnvelope(response: MockHttpServletResponse, code: String, status: Int, retryable: Boolean, hint: () -> Any = { "" }): JsonNode {
        val context = hint()
        val document = DomainJson.readDocument(response.contentAsString)
        assertEquals(
            setOf("code", "message", "retryable"),
            document.fieldNames().asSequence().toSet(),
            "the envelope is exactly §4's {code,message,retryable}$context",
        )
        assertEquals(code, document.get("code").asText(), "envelope code$context")
        assertEquals(retryable, document.get("retryable").asBoolean(), "retryable for $code$context")
        val message = document.get("message").asText()
        assertTrue(message.isNotBlank(), "the message is present$context")
        assertEquals(status, response.status, "HTTP status for $code$context")
        return document
    }

    private fun classpathResourceText(path: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing classpath resource $path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(classpathResourceText(fixturePath), CardContent::class.java)

    private fun fixtureDocument(fixturePath: String): JsonNode = DomainJson.readDocument(classpathResourceText(fixturePath))

    private fun contentWithMeaning(fixturePath: String, meaning: String): CardContent {
        val document = fixtureDocument(fixturePath) as ObjectNode
        document.put("meaning", meaning)
        return DomainJson.mapper.convertValue(document, CardContent::class.java)
    }

    private fun keyOf(content: CardContent): LookupKey =
        LookupKey.of(content.source.language, content.source.phrase)
}
