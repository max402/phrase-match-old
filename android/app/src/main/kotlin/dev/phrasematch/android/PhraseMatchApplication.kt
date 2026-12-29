package dev.phrasematch.android

import android.app.Application
import android.os.Build
import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.KeystoreDeviceTokenStore
import dev.phrasematch.android.account.KeystoreSessionCredentialStore
import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.app.identityClient
import dev.phrasematch.android.app.lookupClient
import dev.phrasematch.android.configuration.AndroidNetworkMonitor
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.DataStoreSettingsStore
import dev.phrasematch.android.configuration.NetworkPolicy
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.onboarding.detectDefaultSource
import dev.phrasematch.android.persistence.PhraseMatchDatabase
import dev.phrasematch.android.persistence.RoomCardStore
import java.util.concurrent.ConcurrentHashMap

/** The process home of the application-owned [AppContainer]: one settings
 *  store, one Room database, one network monitor, one Keystore-backed session
 *  store and one session owner, created here so both activities — and every
 *  ViewModel they build — share them for the life of the process.
 *
 *  The first-launch defaults are computed once, here: a Debug build on
 *  emulator hardware points at `http://127.0.0.1:8080` for `adb reverse`
 *  development, and everything else starts unconfigured. Nothing hosted is
 *  hard-coded, and the installed cleartext exceptions are the same
 *  `pmLocalHttpHosts` host list the build baked into the network security
 *  configuration and into [BuildConfig.PM_LOCAL_HTTP_HOSTS]. */
class PhraseMatchApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = newContainer(this)
    }

    companion object {

        /** Build the production container for [application]. */
        fun newContainer(application: Application): AppContainer {
            val defaults = AppSettings(
                baseUrl = AppSettings.debugEmulatorDefaultBaseUrl(
                    isDebugBuild = BuildConfig.DEBUG,
                    isEmulatorHardware = isEmulatorHardware(),
                ),
                sourceLanguage = detectDefaultSource(application),
                onboardingDone = false,
            )
            // One session store for the process: it keeps one file per backend
            // key, so every backend's session owner reads and writes its own
            // session through the same Keystore-protected store.
            val sessionStore = KeystoreSessionCredentialStore(application)
            // One device token store for the process, and one session
            // owner per backend key (ticket #398): the lookup client and
            // the account factory share the same manager for a backend,
            // so a job submit reads the credential the sign-in wrote and
            // a 401 clears the session the lookup actually used.
            val deviceTokens = KeystoreDeviceTokenStore(application)
            val managers = ConcurrentHashMap<String, AccountSessionManager>()
            fun managerFor(endpoint: BackendEndpoint): AccountSessionManager =
                managers.computeIfAbsent(endpoint.backendKey) { key ->
                    AccountSessionManager(
                        backendKey = key,
                        client = identityClient(ClientConfiguration(endpoint), deviceTokens),
                        store = sessionStore,
                    )
                }
            return AppContainer(
                settingsStore = DataStoreSettingsStore.createDefault(application, defaults),
                networkMonitor = AndroidNetworkMonitor(application),
                networkPolicy = NetworkPolicy.installed(BuildConfig.PM_LOCAL_HTTP_HOSTS),
                clientFactory = { endpoint ->
                    lookupClient(ClientConfiguration(endpoint), managerFor(endpoint), deviceTokens)
                },
                storeFactory = { database, backendKey -> RoomCardStore(checkNotNull(database), backendKey) },
                database = PhraseMatchDatabase.open(application),
                accountFactory = { endpoint -> managerFor(endpoint) },
            )
        }

        /** Standard emulator hardware: the qemu/ranchu and goldfish/vbox
         *  devices and the `sdk_gphone*`/`generic*` products they ship with.
         *  A physical device reports its own board and product and is never
         *  matched here. */
        private fun isEmulatorHardware(): Boolean {
            val hardware = (Build.HARDWARE ?: "").lowercase()
            val product = (Build.PRODUCT ?: "").lowercase()
            return hardware.contains("goldfish") ||
                hardware.contains("ranchu") ||
                hardware.contains("vbox") ||
                hardware.contains("cuttlefish") ||
                product.startsWith("generic") ||
                product.startsWith("sdk_gphone") ||
                product.startsWith("sdk_") ||
                product.contains("cuttlefish")
        }
    }
}
