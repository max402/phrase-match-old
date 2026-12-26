import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// ---- pmLocalHttpHosts: exact-host development cleartext exceptions -------
//
// `-PpmLocalHttpHosts=192.168.1.40,mac-studio.local` lists the exact hosts a
// development machine's cleartext backend is reached at. Each entry becomes a
// `<domain includeSubdomains="false">` entry in the generated
// `network_security_config.xml` (and the same list goes to
// `BuildConfig.PM_LOCAL_HTTP_HOSTS` so the runtime `NetworkPolicy` agrees
// with the installed file host-for-host). A supplied host must pass every
// rule below, or the build fails: this property can never enable public HTTP
// or a wildcard/subdomain-wide cleartext hole. The generated file lives under
// `build/`, so a machine-specific host list never lands in Git.

/** [pmLocalHttpHostsRules] verdict for one supplied entry; the message is the
 *  build failure text, so it names the entry and the rule it broke. */
fun validatePmLocalHttpHost(entry: String): String {
    val host = entry.trim().lowercase()
    require(entry.trim() == host) { "pmLocalHttpHosts entry \"$entry\": host names are case-insensitive — supply it trimmed and plain" }
    require(host.none { it.isWhitespace() }) { "pmLocalHttpHosts entry \"$entry\": a host may not contain whitespace" }
    require('*' !in host) { "pmLocalHttpHosts entry \"$entry\": wildcards are not accepted — list each exact host" }
    require(!host.contains('/') && !host.contains('@') && !host.contains(':')) {
        "pmLocalHttpHosts entry \"$entry\": give a bare host, no scheme, credentials, port or path"
    }
    require(!host.startsWith(".") && !host.endsWith(".")) {
        "pmLocalHttpHosts entry \"$entry\": leading or trailing dots are not accepted — they are wildcard-shaped"
    }
    val labels = host.split('.')
    val allNumeric = labels.all { label -> label.isNotEmpty() && label.all { it in '0'..'9' } }
    if (allNumeric) {
        val octets = labels.takeIf { it.size == 4 }?.map { it.toInt() }
        require(octets != null && octets.all { it <= 255 }) {
            "pmLocalHttpHosts entry \"$entry\": not a valid IPv4 address"
        }
        val loopback = octets[0] == 127 && octets[1] == 0 && octets[2] == 0 && octets[3] == 1
        val rfc1918 = octets[0] == 10 || (octets[0] == 172 && octets[1] in 16..31) || (octets[0] == 192 && octets[1] == 168)
        require(loopback || rfc1918) {
            "pmLocalHttpHosts entry \"$entry\": a public address cannot get a cleartext exception — only 127.0.0.1 and RFC 1918 (10/8, 172.16/12, 192.168/16) are local enough"
        }
        return host
    }
    require(labels.all { label ->
        label.isNotEmpty() &&
            label.length <= 63 &&
            !label.startsWith("-") &&
            !label.endsWith("-") &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }) { "pmLocalHttpHosts entry \"$entry\": not an exact, valid host name (letters, digits and interior hyphens only)" }
    require(host == "localhost" || host.endsWith(".local")) {
        "pmLocalHttpHosts entry \"$entry\": a public host name cannot get a cleartext exception — only localhost and .local names are local enough"
    }
    return host
}

val pmLocalHttpHostsRaw: String = providers.gradleProperty("pmLocalHttpHosts").getOrElse("")
val pmLocalHttpHosts: List<String> = pmLocalHttpHostsRaw
    .split(',')
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .map { validatePmLocalHttpHost(it) }
    .distinct()

val pmLocalHttpHostsJoined: String = pmLocalHttpHosts.joinToString(",")

// ---- pmGoogleServerClientId: the Google sign-in audience (issue #257) -----
//
// `-PpmGoogleServerClientId=1234…-abc.apps.googleusercontent.com` is the
// Google OAuth client id the sign-in flow carries as its audience; the
// backend's PHRASEMATCH_GOOGLE_CLIENT_IDS lists the same ids. It is baked
// into `BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID` at build time and defaults
// to empty: no client id or secret is committed, and an empty value makes
// the Settings account section report sign-in as not configured.

val pmGoogleServerClientId: String = providers.gradleProperty("pmGoogleServerClientId").getOrElse("")

/** The resource name the manifest's `networkSecurityConfig` attribute points
 *  at (via the manifest placeholder below): the committed baseline when no
 *  development hosts were supplied, and a generated file carrying the same
 *  baseline plus the exact-host exceptions when they were. */
val pmNetworkSecurityConfigResource: String =
    if (pmLocalHttpHosts.isEmpty()) "network_security_config" else "pm_local_http_hosts_network_security_config"

val generatePmLocalHttpHostsCleartext = tasks.register("generatePmLocalHttpHostsCleartext") {
    group = "phrasematch"
    description = "Generate the cleartext network security config from -PpmLocalHttpHosts exact hosts"
    inputs.property("pmLocalHttpHosts", pmLocalHttpHostsJoined)
    val baselineFile = file("src/main/res/xml/network_security_config.xml")
    inputs.file(baselineFile)
    val domains = pmLocalHttpHosts
        .filter { it != "localhost" && it != "127.0.0.1" }
        .joinToString("\n") { """        <domain includeSubdomains="false">$it</domain>""" }
    val generatedDir = layout.buildDirectory.dir("generated/res/pmLocalHttpHosts")
    outputs.dir(generatedDir)
    doLast {
        val outRoot = generatedDir.get().asFile
        outRoot.deleteRecursively()
        // The committed baseline stays the single source of truth for the
        // default part of the policy; this copy only inserts the extra exact
        // domains before the closing tag.
        val xml = baselineFile.readText().replace(
            "    </domain-config>",
            if (domains.isEmpty()) "    </domain-config>" else domains + "\n    </domain-config>",
        )
        val xmlDir = outRoot.resolve("xml").also { it.mkdirs() }
        xmlDir.resolve("pm_local_http_hosts_network_security_config.xml").writeText(xml)
    }
}

// The repository's shared contract fixtures, referenced directly (read-only)
// from the JVM unit test resources and the instrumentation test assets.
// The directory itself is the source root, so wire/, seed/, fake/ and any
// future mobile/ path is preserved verbatim. Application resources never
// see these files.
val contractFixtures: File = rootDir.parentFile.resolve("contract/fixtures")
require(contractFixtures.isDirectory) {
    "Contract fixtures directory not found at $contractFixtures"
}

android {
    namespace = "dev.phrasematch.android"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "dev.phrasematch.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        // The project's own runner (androidTest, issue #130): it starts the
        // fixture seam's application, so a test's TestAppContainer — its
        // fixture endpoint, its own database file and its own online status —
        // is the container a launched activity really uses. It is a subclass of
        // AndroidJUnitRunner, so every runner behaviour besides the Application
        // is unchanged, and it lives in the androidTest source set: a Release
        // build contains neither it nor the fixture server it installs.
        testInstrumentationRunner = "dev.phrasematch.android.fixture.PhraseMatchTestRunner"

        // The same host list the generated network security config carries,
        // so NetworkPolicy.installed() models the installed file exactly.
        buildConfigField("String", "PM_LOCAL_HTTP_HOSTS", "\"$pmLocalHttpHostsJoined\"")

        // The Google OAuth client the sign-in requests carry as their
        // audience (issue #257); empty unless -PpmGoogleServerClientId
        // supplied it, in which case the account section reports the
        // feature as not configured.
        buildConfigField("String", "PM_GOOGLE_SERVER_CLIENT_ID", "\"$pmGoogleServerClientId\"")

        // The manifest attribute names whichever config this build installs.
        manifestPlaceholders["pmNetworkSecurityConfigFile"] = pmNetworkSecurityConfigResource
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // When development hosts were supplied, the generated file replaces the
    // committed baseline wholesale: exactly one network_security_config.xml
    // is merged, and the baseline never has to be edited per machine.
    if (pmLocalHttpHosts.isNotEmpty()) {
        // A generated resource of its own name — no collision with the
        // committed baseline, which stays installed but unreferenced.
        sourceSets["main"].res.srcDir(layout.buildDirectory.dir("generated/res/pmLocalHttpHosts"))
    }

    sourceSets["test"].resources.srcDir(contractFixtures)
    sourceSets["androidTest"].assets.srcDir(contractFixtures)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Room's schema exporter writes the versioned database description next to
// the sources (android/app/schemas/<database class>/1.json), where the
// migration tooling and reviewers can diff it. The file is committed so
// reviewers see schema changes; Room rejects a mismatched or unmigrated
// database when it is opened.
ksp {
    arg("room.schemaLocation", projectDir.resolve("schemas").toString())
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)
    implementation(libs.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    // Room 2.7 merged the Flow/suspend KTX surface into room-runtime, and
    // 2.8.5 is the newest line whose AAR metadata stays below this project's
    // compileSdk 36 (room-runtime declares minCompileSdk 34).
    implementation(libs.datastore.preferences)
    // Google sign-in (issue #257): the credential manager APIs, their Play
    // services implementation, and the Google ID token credential type.
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.espresso.core)
    // The like's terms dialog test (#381) drives the production client
    // against MockWebServer on the device, the same dependency the JVM unit
    // tests already use.
    androidTestImplementation(libs.mockwebserver)
    // The persistence tests run on-device: Room's migration test helpers and
    // runTest/UnconfinedTestDispatcher for the Flow-shaped CardStore reads.
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.coroutines.test)
}

// AGP wires a Provider-based srcDir to its producing task automatically; this
// generated directory is supplied by a plain task, so the lifecycle hook
// states the dependency: preBuild precedes every resource merge.
if (pmLocalHttpHosts.isNotEmpty()) {
    tasks.named("preBuild") {
        dependsOn(generatePmLocalHttpHostsCleartext)
    }
}
