package dev.phrasematch.android.configuration

import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.network.FetchedCard
import dev.phrasematch.android.network.PhraseMatchClient
import dev.phrasematch.android.persistence.CardStore
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import dev.phrasematch.android.persistence.PhraseMatchDatabase
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GH-58/5 (issue #79) on the JVM: the session owner's replacement rules,
 * endpoint equivalence, target-only changes, validation and policy failures,
 * dirty-draft confirmation, connectivity silence, and the settings store's
 * first-launch/clear distinction across dependency recreation.
 *
 * Containers here run on [UnconfinedTestDispatcher] (through [TestScope]) with
 * in-memory fakes for the store, client, card store and network monitor, so
 * every emission, mutex handoff and session swap settles before the next line
 * of the test. The Room database parameter is null: no Room instance can open
 * on a plain JVM, and the injected fakes never touch it.
 */
class BackendSessionTest {

    // ---- first-launch defaults ---------------------------------------------

    @Test
    fun defaultBaseUrlIsLoopbackOnlyForDebugEmulators() {
        assertEquals(
            "http://127.0.0.1:8080",
            AppSettings.debugEmulatorDefaultBaseUrl(isDebugBuild = true, isEmulatorHardware = true),
        )
        assertNull(AppSettings.debugEmulatorDefaultBaseUrl(isDebugBuild = false, isEmulatorHardware = true))
        assertNull(AppSettings.debugEmulatorDefaultBaseUrl(isDebugBuild = true, isEmulatorHardware = false))
        assertNull(AppSettings.debugEmulatorDefaultBaseUrl(isDebugBuild = false, isEmulatorHardware = false))
        assertEquals(TargetVisibility.BOTH, AppSettings(baseUrl = null).targets)
    }

    // ---- session construction and replacement ------------------------------

    @Test
    fun defaultsBuildOneSessionScopedToTheNormalizedBackendKey() = runTest(UnconfinedTestDispatcher()) {
        val store = RecordingStore(AppSettings("https://PILOT.example.org:443/pm/"))
        val clients = mutableListOf<FakeClient>()
        val cardStores = mutableListOf<FakeCardStore>()
        val container = container(store, this, clients, cardStores)

        val session = container.session.value
        assertNotNull("the first persisted settings must produce a session", session)
        assertEquals("https://pilot.example.org/pm", session!!.endpoint.backendKey)
        assertEquals(TargetVisibility.BOTH, container.settings.value.targets)
        assertEquals(1, clients.size)
        assertEquals("https://pilot.example.org/pm", cardStores.single().backendKey)
        assertTrue(session.scope.isActive)
    }

    @Test
    fun targetOnlyChangeKeepsSessionIdentityClientStoreAndScope() = runTest(UnconfinedTestDispatcher()) {
        val store = RecordingStore(AppSettings("https://alpha.example.org"))
        val clients = mutableListOf<FakeClient>()
        val cardStores = mutableListOf<FakeCardStore>()
        val container = container(store, this, clients, cardStores)
        val before = container.session.value!!

        container.apply(AppSettings("https://alpha.example.org", TargetVisibility.ENGLISH)).getOrThrow()

        val after = container.session.value!!
        assertSame(before, after)
        assertEquals(before.id, after.id)
        assertTrue(after.scope.isActive)
        assertEquals(TargetVisibility.ENGLISH, container.settings.value.targets)
        assertEquals("https://alpha.example.org", container.settings.value.baseUrl)
        assertEquals(1, clients.size) // still the one client built for the one backend
        assertEquals(0, (clients.single().lookups + clients.single().jsonCalls))
    }

    @Test
    fun equivalentEndpointsKeepTheLiveSession() = runTest(UnconfinedTestDispatcher()) {
        val store = RecordingStore(AppSettings("https://pilot.example.org/pm"))
        val container = container(store, this, mutableListOf(), mutableListOf())
        val before = container.session.value!!

        container.apply(AppSettings("HTTPS://PILOT.example.org:443/pm/")).getOrThrow()

        assertSame(before, container.session.value)
        assertEquals(
            "HTTPS://PILOT.example.org:443/pm/", // the typed spelling is what the store keeps
            container.settings.value.baseUrl,
        )
    }

    @Test
    fun backendReplacementCancelsThePreviousScopeAndClearsItsState() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("https://alpha.example.org"))
            val clients = mutableListOf<FakeClient>()
            val cardStores = mutableListOf<FakeCardStore>()
            val sessionScopes = mutableListOf<CoroutineScope>()
            val container = container(store, this, clients, cardStores, sessionScopes)
            val sessionA = container.session.value!!
            val activeLookup = sessionA.scope.launch { hang() }

            container.apply(AppSettings("https://beta.example.org")).getOrThrow()

            val sessionB = container.session.value!!
            assertNotSame(sessionA, sessionB)
            assertNotEquals(sessionA.id, sessionB.id)
            assertNotSame(sessionA.scope, sessionB.scope)
            assertTrue("operations in the replaced session's scope must be cancelled", activeLookup.isCancelled)
            assertFalse(sessionA.scope.isActive)
            assertTrue(sessionB.scope.isActive)
            assertSame("only the new session's state is visible", sessionB, container.session.value)
            assertEquals("https://beta.example.org", sessionB.endpoint.backendKey)
            assertEquals(2, clients.size) // a fresh client per session
            assertEquals(listOf("https://alpha.example.org", "https://beta.example.org"), cardStores.map { it.backendKey })
            assertEquals(2, sessionScopes.size)

            // An explicit clear cancels the last session too.
            container.apply(AppSettings(null)).getOrThrow()
            assertNull(container.session.value)
            assertFalse(sessionB.scope.isActive)
        }

    // ---- failures preserve everything --------------------------------------

    @Test
    fun invalidEndpointLeavesSettingsAndSessionUnchanged() = runTest(UnconfinedTestDispatcher()) {
        val store = RecordingStore(AppSettings("https://alpha.example.org"))
        val container = container(store, this, mutableListOf(), mutableListOf())
        val before = container.session.value!!
        val savedBefore = store.saves

        val result = container.apply(AppSettings("https://user:pass@example.org/x?q=1#f"))

        assertTrue(result.isFailure)
        val rejection = result.exceptionOrNull() as InvalidEndpointException
        assertEquals(EndpointRejection.QUERY_NOT_ALLOWED, rejection.rejection)
        assertEquals(savedBefore, store.saves)
        assertEquals("https://alpha.example.org", container.settings.value.baseUrl)
        assertSame(before, container.session.value)
        assertTrue(before.scope.isActive)
    }

    @Test
    fun persistenceFailureKeepsOldSettingsAndSession() = runTest(UnconfinedTestDispatcher()) {
        val store = RecordingStore(AppSettings("https://alpha.example.org"))
        val container = container(store, this, mutableListOf(), mutableListOf())
        val before = container.session.value!!
        store.failure = IOException("disk full")

        val result = container.apply(AppSettings("https://beta.example.org", TargetVisibility.GERMAN))

        assertTrue(result.isFailure)
        assertTrue("persistence failure surfaces the store's own error", result.exceptionOrNull() is IOException)
        assertEquals("https://alpha.example.org", container.settings.value.baseUrl)
        assertEquals(TargetVisibility.BOTH, container.settings.value.targets)
        assertSame(before, container.session.value)
        assertTrue(before.scope.isActive)
    }

    @Test
    fun unapprovedLocalHttpHostIsRefusedByTheInstalledPolicyBeforePersisting() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("https://alpha.example.org"))
            val container = container(store, this, mutableListOf(), mutableListOf(), policy = NetworkPolicy.installed(""))
            val before = container.session.value!!
            val savedBefore = store.saves

            val result = container.apply(AppSettings("http://192.168.1.40:8080"))

            val failure = result.exceptionOrNull() as InstalledCleartextException
            assertEquals("192.168.1.40", failure.host)
            assertEquals(savedBefore, store.saves)
            assertSame(before, container.session.value)

            // The same host is acceptable once the build installed an exception for it.
            val withException = container(
                RecordingStore(AppSettings("http://127.0.0.1:8080")),
                this,
                mutableListOf(),
                mutableListOf(),
                policy = NetworkPolicy.installed("192.168.1.40"),
            )
            withException.apply(AppSettings("http://192.168.1.40:8080")).getOrThrow()
            assertEquals("http://192.168.1.40:8080", withException.session.value!!.endpoint.backendKey)
        }

    @Test
    fun unparseableStoredSettingsReadAsUnconfiguredWithoutBreakingTheContainer() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("http://bad host!"))
            val container = container(store, this, mutableListOf(), mutableListOf())
            assertNull(container.session.value)
            assertEquals("http://bad host!", container.settings.value.baseUrl)
        }

    @Test
    fun storedLocalHttpHostRefusedByTheInstalledPolicyBuildsNoSession() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("http://192.168.1.40:8080"))
            val clients = mutableListOf<FakeClient>()
            val container = container(store, this, clients, mutableListOf(), policy = NetworkPolicy.installed(""))

            assertNull(container.session.value)
            assertTrue(clients.isEmpty())
            assertEquals("http://192.168.1.40:8080", container.settings.value.baseUrl)
        }

    @Test
    fun cancelledSaveStaysACancellationInsteadOfAFailureResult() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("https://alpha.example.org"))
            val container = container(store, this, mutableListOf(), mutableListOf())
            store.failure = CancellationException("cancelled")

            val outcome = runCatching { container.apply(AppSettings("https://beta.example.org")) }

            assertTrue(outcome.exceptionOrNull() is CancellationException)
        }

    @Test
    fun settingsReadAsNotLoadedUntilTheStoreEmits() = runTest(UnconfinedTestDispatcher()) {
        val silent = object : SettingsStore {
            override val settings: Flow<AppSettings> = emptyFlow()
            override suspend fun save(settings: AppSettings) {}
        }
        assertFalse(container(silent, this, mutableListOf(), mutableListOf()).settingsLoaded.value)

        val store = RecordingStore(AppSettings(null))
        assertTrue(container(store, this, mutableListOf(), mutableListOf()).settingsLoaded.value)
    }

    // ---- dirty-draft confirmation ------------------------------------------

    @Test
    fun dirtyDraftHoldsABackendChangeUntilConfirmationAndCancelKeepsEverything() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("https://alpha.example.org"))
            val container = container(store, this, mutableListOf(), mutableListOf())
            val sessionA = container.session.value!!
            val draftInA = sessionA.scope.launch { hang() }
            val editor = UUID.randomUUID()
            container.registerDirtyDraft(editor, dirty = true)

            val candidate = AppSettings("https://beta.example.org", TargetVisibility.GERMAN)
            container.apply(candidate).getOrThrow()

            // Nothing moved: not persisted, not cancelled, not replaced.
            assertEquals(candidate, container.pendingSettings.value)
            assertEquals("https://alpha.example.org", container.settings.value.baseUrl)
            assertSame(sessionA, container.session.value)
            assertTrue(draftInA.isActive)

            container.cancelBackendChange()
            assertNull(container.pendingSettings.value)
            assertEquals("https://alpha.example.org", container.settings.value.baseUrl)
            assertSame(sessionA, container.session.value)
            assertTrue(draftInA.isActive)

            // Confirming instead applies it once.
            container.apply(candidate).getOrThrow()
            container.confirmBackendChange().getOrThrow()
            assertNull(container.pendingSettings.value)
            assertEquals(candidate, container.settings.value)
            assertEquals("https://beta.example.org", container.session.value!!.endpoint.backendKey)
            assertTrue(draftInA.isCancelled)

            // With the draft no longer dirty the next change needs no confirmation.
            container.registerDirtyDraft(editor, dirty = false)
            container.apply(AppSettings("https://gamma.example.org")).getOrThrow()
            assertNull(container.pendingSettings.value)
            assertEquals("https://gamma.example.org", container.session.value!!.endpoint.backendKey)
        }

    @Test
    fun dirtyConfirmationWaitsForEveryRegisteredEditorAndTargetChangesNeverWait() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("https://alpha.example.org"))
            val container = container(store, this, mutableListOf(), mutableListOf())
            val editorOne = UUID.randomUUID()
            val editorTwo = UUID.randomUUID()
            container.registerDirtyDraft(editorOne, dirty = true)
            container.registerDirtyDraft(editorTwo, dirty = true)

            container.registerDirtyDraft(editorOne, dirty = false)
            container.apply(AppSettings("https://beta.example.org")).getOrThrow()
            assertNotNull("editorTwo is still dirty", container.pendingSettings.value)

            // A target-only change needs no confirmation even while dirty.
            container.apply(AppSettings("https://alpha.example.org", TargetVisibility.ENGLISH)).getOrThrow()
            assertEquals(TargetVisibility.ENGLISH, container.settings.value.targets)

            container.registerDirtyDraft(editorTwo, dirty = false)
            container.apply(AppSettings("https://gamma.example.org")).getOrThrow()
            assertNull(container.pendingSettings.value)
            assertEquals("https://gamma.example.org", container.session.value!!.endpoint.backendKey)
        }

    @Test
    fun explicitClearOfADirtyBackendAlsoWaitsForConfirmation() =
        runTest(UnconfinedTestDispatcher()) {
            val store = RecordingStore(AppSettings("https://alpha.example.org"))
            val container = container(store, this, mutableListOf(), mutableListOf())
            val sessionA = container.session.value!!
            val operation = sessionA.scope.launch { hang() }
            container.registerDirtyDraft(UUID.randomUUID(), dirty = true)

            container.apply(AppSettings(null)).getOrThrow()

            assertEquals(AppSettings(null), container.pendingSettings.value)
            assertSame(sessionA, container.session.value)
            assertTrue(operation.isActive)

            container.cancelBackendChange()
            assertSame(sessionA, container.session.value)
            assertTrue(operation.isActive)
        }

    // ---- connectivity is information, not a trigger -------------------------

    @Test
    fun connectivityChangesStartNoRequestsAndGateNoState() = runTest(UnconfinedTestDispatcher()) {
        val store = RecordingStore(AppSettings("https://alpha.example.org"))
        val monitor = FakeNetworkMonitor(connected = true)
        val clients = mutableListOf<FakeClient>()
        val container = container(store, this, clients, mutableListOf(), monitor = monitor)
        val session = container.session.value!!

        monitor.set(connected = false)
        monitor.set(connected = true)

        assertEquals(0, clients.single().lookups)
        assertEquals(0, clients.single().jsonCalls)
        assertSame(session, container.session.value)
    }

    // ---- settings survive dependency recreation ------------------------------

    @Test
    fun newDataStoreRoundTripsSavedSettingsAndKeepsAnExplicitClearAClear() {
        val dir = createTempDir()
        val file = File(dir, "phrasematch_settings.preferences_pb")
        val emulatorDefaults = AppSettings("http://127.0.0.1:8080")
        try {
            val first = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                // First launch: the injected defaults, nothing written yet.
                assertEquals(emulatorDefaults, first.settings.first())
                first.save(AppSettings("https://pilot.example.org", TargetVisibility.GERMAN))
            }
            first.close()

            val second = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                // AC1: the saved value survived recreation of everything above
                // the store, and it wins over the defaults.
                assertEquals(AppSettings("https://pilot.example.org", TargetVisibility.GERMAN), second.settings.first())

                // AC2: null is an explicit clear, not a return to defaults.
                second.save(AppSettings(null, TargetVisibility.ENGLISH))
            }
            second.close()

            val third = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                assertEquals(AppSettings(null, TargetVisibility.ENGLISH), third.settings.first())
            }
            third.close()
        } finally {
            file.delete()
            dir.delete()
        }
    }

    @Test
    fun recreatedContainerRebuildsTheSessionFromSavedSettings() {
        val dir = createTempDir()
        val file = File(dir, "phrasematch_settings.preferences_pb")
        try {
            val first = DataStoreSettingsStore.create(file, AppSettings(null))
            runBlocking { first.save(AppSettings("https://pilot.example.org", TargetVisibility.ENGLISH)) }
            first.close()

            val store = DataStoreSettingsStore.create(file, AppSettings(null))
            val container = AppContainer(
                settingsStore = store,
                networkMonitor = FakeNetworkMonitor(connected = true),
                networkPolicy = NetworkPolicy.installed(""),
                clientFactory = { endpoint -> FakeClient(endpoint.backendKey) },
                storeFactory = { _, backendKey -> FakeCardStore(backendKey) },
                database = null,
            )
            runBlocking {
                // The container reads its store asynchronously; give the real
                // file read a moment, then require the session it implies.
                withTimeout(30_000) {
                    while (container.session.value == null) { delay(50) }
                }
                assertEquals(AppSettings("https://pilot.example.org", TargetVisibility.ENGLISH), container.settings.value)
                assertEquals("https://pilot.example.org", container.session.value!!.endpoint.backendKey)
                assertEquals(TargetVisibility.ENGLISH, container.settings.value.targets)
            }
            store.close()
        } finally {
            file.delete()
            dir.delete()
        }
    }

    // ---- helpers -------------------------------------------------------------

    private fun container(
        store: SettingsStore,
        testScope: TestScope,
        clients: MutableList<FakeClient>,
        cardStores: MutableList<FakeCardStore>,
        sessionScopes: MutableList<CoroutineScope> = mutableListOf(),
        policy: NetworkPolicy = NetworkPolicy.installed(""),
        monitor: NetworkMonitor = FakeNetworkMonitor(connected = true),
    ): AppContainer = AppContainer(
        settingsStore = store,
        networkMonitor = monitor,
        networkPolicy = policy,
        clientFactory = { endpoint -> FakeClient(endpoint.backendKey).also { clients += it } },
        storeFactory = { _, backendKey -> FakeCardStore(backendKey).also { cardStores += it } },
        database = null,
        containerScope = CoroutineScope(testScope.coroutineContext + SupervisorJob()),
        sessionScopeFactory = { CoroutineScope(testScope.coroutineContext + SupervisorJob()).also { sessionScopes += it } },
    )

    private fun createTempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "pm-test-" + UUID.randomUUID())
        dir.mkdirs()
        return dir
    }

    private suspend fun hang(): Nothing = suspendCancellableCoroutine { }

    private class RecordingStore(initial: AppSettings) : SettingsStore {
        private val flow = MutableStateFlow(initial)
        override val settings: Flow<AppSettings> = flow
        var saves = 1
        var failure: Throwable? = null

        override suspend fun save(settings: AppSettings) {
            saves += 1
            failure?.let { throw it }
            flow.value = settings
        }
    }

    private class FakeNetworkMonitor(connected: Boolean) : NetworkMonitor {
        private val flow = MutableStateFlow(connected)
        override val connected = flow
        fun set(connected: Boolean) {
            flow.value = connected
        }
    }

    private class FakeClient(val backendKey: String) : PhraseMatchClient {
        var lookups = 0
        var jsonCalls = 0

        override fun lookup(phrase: String): Flow<LookupEvent> {
            lookups += 1
            return emptyFlow()
        }

        override suspend fun history(credential: String, limit: Int, before: String?): HistoryPage {
            jsonCalls += 1
            throw UnsupportedOperationException("unused")
        }

        override suspend fun fetchCard(id: UUID): FetchedCard {
            jsonCalls += 1
            throw UnsupportedOperationException("unused")
        }

        override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard {
            jsonCalls += 1
            throw UnsupportedOperationException("unused")
        }
    }

    private class FakeCardStore(val backendKey: String) : CardStore {
        override suspend fun card(id: UUID): CardEnvelope? = null
        override suspend fun card(phrase: String): CardEnvelope? = null
        override fun observeCard(id: UUID): Flow<CardEnvelope?> = flowOf(null)
        override suspend fun recordCompletion(card: CardEnvelope, submittedPhrase: String, completedAt: java.time.Instant) {}
        override suspend fun upsert(card: CardEnvelope) {}
        override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> = flowOf(emptyList())
        override suspend fun mergeServerHistory(page: HistoryPage) {}
        override fun serverHistory(): Flow<List<HistoryItem>> = flowOf(emptyList())
        override suspend fun clearAll() {}
    }
}
