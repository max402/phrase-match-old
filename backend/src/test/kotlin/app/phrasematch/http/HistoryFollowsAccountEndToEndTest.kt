package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.GoogleTokenVerifier
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import org.junit.jupiter.api.AfterEach
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * Feature 3 (AC21): the story "A writer's lookup history follows their
 * account", end to end. The production application runs against a real
 * PostgreSQL container on an ephemeral port with the lookup-job worker on and
 * every `phrasematch.provider.live.*` setting unset, so the deterministic
 * fixture provider answers; the Google verifier is replaced by a story fake
 * that reads `story:<subject>:<nonce>` tokens. The journey itself runs in
 * `web/e2e/story-journey.mjs`: three devices drive the real `bindLookupPage`
 * through a real companion proxy into this backend, signing in with the
 * story tokens, and assert the eight steps of the ticket. A missing Node
 * binary fails the test rather than skipping it — the journey is the test.
 */
@Testcontainers
class HistoryFollowsAccountEndToEndTest {

    private companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        /** How long the journey may take before it is declared hung. */
        private val JOURNEY_TIMEOUT: Duration = Duration.ofSeconds(120)
    }

    /** The application this suite starts, closed after the test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    @Test
    fun lookupHistoryFollowsTheAccount() {
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java, TestConfiguration::class.java)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
                // The fixture provider answers through the worker; live calls stay off.
                "--phrasematch.lookup-worker.enabled=true",
            )
        startedApps += context
        val port = (context as ServletWebServerApplicationContext).webServer!!.port

        val process = ProcessBuilder("node", "../web/e2e/story-journey.mjs", "http://127.0.0.1:$port")
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().forEachLine { line -> output.appendLine(line) }
        }
        reader.start()
        if (!process.waitFor(JOURNEY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            reader.join(5_000)
            fail("the story journey did not finish within ${JOURNEY_TIMEOUT.seconds} seconds:\n$output")
        }
        reader.join(5_000)
        assertEquals(
            0,
            process.exitValue(),
            "the story journey failed against http://127.0.0.1:$port:\n$output",
        )
    }

    /**
     * The story fake verifier: `story:<subject>:<nonce>` verifies to
     * [VerifiedGoogleIdentity] carrying exactly that nonce, so the exchange
     * spends the nonce the nonce route just issued; anything else is refused
     * like an unreadable token.
     */
    @Configuration
    private class TestConfiguration {
        @Bean
        @Primary
        fun storyGoogleTokenVerifier(): GoogleTokenVerifier = GoogleTokenVerifier { idToken ->
            val rest = idToken.removePrefix("story:")
            val separator = rest.lastIndexOf(':')
            if (!idToken.startsWith("story:") || separator <= 0 || separator == rest.length - 1) {
                throw GoogleTokenRejectedException("the story verifier knows no such token")
            }
            VerifiedGoogleIdentity(
                subject = rest.substring(0, separator),
                email = null,
                displayName = null,
                nonce = rest.substring(separator + 1),
            )
        }
    }
}
