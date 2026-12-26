package dev.phrasematch.android

import android.app.Application
import android.os.Build
import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.KeystoreDeviceTokenStore
import dev.phrasematch.android.account.KeystoreSessionCredentialStore
import dev.phrasematch.android.account.OkHttpIdentityClient
import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.configuration.AndroidNetworkMonitor
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.DataStoreSettingsStore
import dev.phrasematch.android.configuration.NetworkPolicy
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.OkHttpPhraseMatchClient
import dev.phrasematch.android.onboarding.detectDefaultSource
import dev.phrasematch.android.persistence.PhraseMatchDatabase
import dev.phrasematch.android.persistence.RoomCardStore

/** The process home of the application-owned [AppContainer]: one settings
 *  store, one Room database, one network monitor, one Keystore-backed session
 *  store, one Keystore-backed device token store and one session owner,
 *  created here so both activities — and every ViewModel they build — share
 *  them for the life of the process.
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
            // One device token store for the process, so every client the
            // factory builds — for any backend — proves ownership of the jobs
            // it submits with the same Keystore-protected installation token.
            val deviceTokenStore = KeystoreDeviceTokenStore(application)
            return AppContainer(
                settingsStore = DataStoreSettingsStore.createDefault(application, defaults),
                networkMonitor = AndroidNetworkMonitor(application),
                networkPolicy = NetworkPolicy.installed(BuildConfig.PM_LOCAL_HTTP_HOSTS),
                clientFactory = { endpoint ->
                    OkHttpPhraseMatchClient(
                        ClientConfiguration(endpoint),
                        deviceToken = deviceTokenStore::token,
                    )
                },
                storeFactory = { database, backendKey -> RoomCardStore(checkNotNull(database), backendKey) },
                database = PhraseMatchDatabase.open(application),
                accountFactory = { endpoint ->
                    AccountSessionManager(
                        backendKey = endpoint.backendKey,
                        client = OkHttpIdentityClient(ClientConfiguration(endpoint)),
                        store = sessionStore,
                    )
                },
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
