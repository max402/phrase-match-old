import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.util.UUID

plugins {
    kotlin("jvm") version "2.2.21"
    // Architect note (T-001): Spring proxies configuration classes and other
    // annotated beans, which needs open subclasses — the allopen plugin at the
    // same pinned Kotlin version provides exactly that, nothing else.
    kotlin("plugin.spring") version "2.2.21"
    // GH-247: the 4.0.x line, whose managed versions meet the security floors
    // recorded in `DependencyVersionsTest` without any BOM property override.
    // 4.1/4.2 are blocked by their Flyway CLI, which fails in `generateJooq`
    // with the `org.flywaydb` exclude on the generator classpath below.
    id("org.springframework.boot") version "4.0.11"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "app.phrasematch"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    // Actuator (#145): the health endpoint's named groups and probes give
    // database-aware readiness on the same server as GET /health. Only the
    // health endpoint is exposed over HTTP — application.yml's
    // `management.endpoints.web.exposure.include` decides that, not this
    // dependency.
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Storage stack (T-005): Spring JDBC for the card store, Flyway for the
    // schema. flyway-database-postgresql is what makes Flyway 11 accept a
    // PostgreSQL server; versions come from the Boot bill of materials.
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    // Boot 4 moved Flyway's auto-configuration out of `spring-boot-autoconfigure`
    // into its own `spring-boot-flyway` module
    // (`org.springframework.boot.flyway.autoconfigure`), so the migrations under
    // `db/migration` need that module on the classpath to run at startup. The
    // Flyway libraries themselves stay declared above — Boot's module supplies
    // the autoconfiguration, not Flyway — and they are the same pair the jOOQ
    // generator's classpath mirrors, so generator and runtime migrate on one
    // Flyway version.
    implementation("org.springframework.boot:spring-boot-flyway")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // Pinned Draft 2020-12 validator for the shared contract schema (domain/).
    // 1.5.x is the Jackson-2 line the domain JSON code (`domain/DomainJson.kt`,
    // `domain/CardContentSchema.kt`, `provider/live/DraftRequestEncoder.kt`) is
    // written against; 2.x/3.x are the Jackson-3 line. Spring Boot 4 manages
    // both bills of materials, so this pin keeps the Jackson 2 artifacts on the
    // managed 2.21.x line next to the Jackson 3 databind Boot 4 itself uses.
    implementation("com.networknt:json-schema-validator:1.5.9")
    // Generated jOOQ models (#147) live in the main source set, so the
    // runtime needs the jOOQ artifacts they compile against. The version
    // comes from the Boot bill of materials (the same 3.19.x line the
    // platform ships), keeping runtime and generator on one jOOQ version.
    implementation("org.jooq:jooq")
    // GH-159: Google ID-token verification. Only the JOSE primitives are used
    // — parse a signed JWT, pin RS256, verify the signature against Google's
    // published RSA key for the token's `kid` — so the plain JOSE library is
    // the whole dependency: no Spring Security, no OAuth2 client stack, no
    // authorization-code exchange, and therefore no client secret to keep.
    // RSASSAVerifier's RSA path is pure JCA, so this jar's only required
    // dependency is itself. The Boot bill of materials does not manage this
    // artifact, so the version is pinned here — like archunit and the contract
    // validator — and an upgrade goes through its own change.
    implementation("com.nimbusds:nimbus-jose-jwt:10.0.1")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // Boot 4 split its test support into per-area modules, so the MockMvc slice
    // support (`@AutoConfigureMockMvc`, now in
    // `org.springframework.boot.webmvc.test.autoconfigure`) no longer rides in
    // with spring-boot-test-autoconfigure and is declared here.
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    // Package-boundary rule for the production packages (#144). Pinned
    // deliberately; upgrades go through their own change.
    testImplementation("com.tngtech.archunit:archunit:1.5.1")
    // Real PostgreSQL for the storage suite (poc-plan §8: "Run migrations,
    // atomic card/history writes ... against PostgreSQL Testcontainers").
    // Testcontainers 2.0 renamed every module artifact with a
    // `testcontainers-` prefix (`junit-jupiter` -> `testcontainers-junit-jupiter`,
    // `postgresql` -> `testcontainers-postgresql`); the Java packages the suite
    // imports are unchanged. Versions still come from the Boot bill of materials.
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// #147: jOOQ code generation. The generator's tools (jOOQ codegen, the Flyway
// CLI, and the PostgreSQL driver) live on their own configuration so the
// generator never depends on — and never changes with — the runtime
// datasource configuration. Versions come from the Boot bill of materials
// like every other dependency here.
val jooqGenerator: Configuration = configurations.create("jooqGenerator") {
    description = "Classpath for the generateJooq task (#147): jOOQ codegen, Flyway CLI, PostgreSQL driver."
    isCanBeConsumed = false
}

dependencies {
    jooqGenerator("org.jooq:jooq-codegen")
    jooqGenerator("org.flywaydb:flyway-commandline") {
        // The CLI jar's Main only needs flyway-core plus the database module
        // for the target engine; the rest of its 11.7.2 POM lists modules
        // that were not published until later Flyway versions (the
        // flyway-verb-* and flyway-nc-* artifacts do not exist at 11.7.2)
        // and drags in a driver for every database the CLI can talk to.
        // Keep the CLI and exactly the runtime's own Flyway modules.
        exclude(group = "org.flywaydb")
        // slf4j-nop would swallow every jOOQ log line, including the errors
        // of a failed generation; logback-classic below replaces it.
        exclude(module = "slf4j-nop")
    }
    jooqGenerator("org.flywaydb:flyway-core")
    jooqGenerator("org.flywaydb:flyway-database-postgresql")
    jooqGenerator("org.postgresql:postgresql")
    jooqGenerator("ch.qos.logback:logback-classic")
}

/**
 * #147: Generates the jOOQ models under `build/generated-src/jooq` from a
 * disposable, migrated PostgreSQL.
 *
 * One invocation of this task starts the approved vector image — the single
 * `image:` line of the repository's compose.yaml, so generation runs against
 * the same engine development, test, and CI use — applies the backend's
 * Flyway migrations to it, generates `app.phrasematch.storage.jooq` from the
 * migrated schema, and stops the instance again, on success or failure.
 *
 * The disposable instance is published on loopback only (#198), and the
 * generator's JDBC URL is always that instance's own mapped port. Runtime
 * datasource properties such as `PHRASEMATCH_DB_URL` (the `application.yml`
 * default) are never consulted, so generation cannot be redirected at a
 * long-running database by the environment.
 */
abstract class GenerateJooqTask : DefaultTask() {

    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Inject
    abstract val javaToolchainServices: JavaToolchainService

    /** jOOQ codegen, Flyway CLI, and driver jars; also invalidates outputs on change. */
    @get:InputFiles
    abstract val generatorClasspath: ConfigurableFileCollection

    /** The Flyway migrations the disposable database is migrated with. */
    @get:InputDirectory
    abstract val migrationsDir: DirectoryProperty

    /** The compose.yaml whose single `image:` line names the disposable database image. */
    @get:InputFile
    abstract val composeFile: RegularFileProperty

    /** Where `app.phrasematch.storage.jooq` is written. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** scratch file for the jOOQ codegen XML configuration, rewritten per run. */
    @get:Internal
    abstract val codegenConfigFile: RegularFileProperty

    private var lastErrorOutput = ""

    /** #198: the only Docker port mapping this task accepts, one loopback line. */
    private val loopbackPortMapping = Regex("""127\.0\.0\.1:(\d{1,5})""")

    private fun docker(args: List<String>, captureStdout: Boolean = false): Pair<Int, String> {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = execOperations.exec {
            commandLine(listOf("docker") + args)
            // The same Rancher Desktop socket fallback the Test task setup
            // uses: Docker on the owner's Mac is not at the default socket
            // path, and an externally set DOCKER_HOST always wins.
            val externalHost = System.getenv("DOCKER_HOST")
            when {
                externalHost != null -> environment("DOCKER_HOST", externalHost)
                File("/Users/max/.rd/docker.sock").exists() ->
                    environment("DOCKER_HOST", "unix:///Users/max/.rd/docker.sock")
            }
            standardOutput = stdout
            errorOutput = stderr
            isIgnoreExitValue = true
        }
        lastErrorOutput = stderr.toString(Charsets.UTF_8).trim()
        return result.exitValue to
            if (captureStdout) stdout.toString(Charsets.UTF_8).trim() else ""
    }

    @TaskAction
    fun generate() {
        val compose = composeFile.get().asFile
        val images = Regex("""(?m)^\s*image:\s*(\S+)\s*$""")
            .findAll(compose.readText())
            .map { it.groupValues[1] }
            .toList()
        require(images.size == 1) {
            "Expected exactly one database image in $compose, found: $images"
        }

        val containerName = "phrasematch-jooq-gen-${UUID.randomUUID().toString().take(8)}"
        val outputDirectory = outputDir.get().asFile
        // Start every run from an empty target so a stale file from an older
        // schema can never survive into the generated sources.
        outputDirectory.deleteRecursively()
        outputDirectory.mkdirs()

        val java = javaToolchainServices.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }.get().executablePath.asFile.absolutePath

        try {
            val (runStatus, runOutput) = docker(
                listOf(
                    "run", "-d", "--name", containerName,
                    "-e", "POSTGRES_USER=phrasematch",
                    "-e", "POSTGRES_PASSWORD=phrasematch",
                    "-e", "POSTGRES_DB=phrasematch",
                    // #198: publish the disposable database on loopback only,
                    // so other machines cannot connect to it. Docker still
                    // assigns the ephemeral host port itself.
                    "-p", "127.0.0.1::5432",
                    images.single(),
                )
            )
            check(runStatus == 0) {
                "docker run of ${images.single()} as $containerName failed " +
                    "(exit $runStatus): $lastErrorOutput\n$runOutput"
            }
            logger.lifecycle("generateJooq: started disposable ${images.single()} as $containerName")

            val jdbcUrl = waitUntilReady(containerName)
            logger.lifecycle("generateJooq: disposable PostgreSQL ready at $jdbcUrl")

            // Apply the shipped migrations with the Flyway the runtime uses.
            execJava(
                java,
                listOf(
                    "org.flywaydb.commandline.Main",
                    "-url=$jdbcUrl",
                    "-user=phrasematch",
                    "-password=phrasematch",
                    "-locations=filesystem:${migrationsDir.get().asFile.absolutePath}",
                    "migrate",
                ),
                "Flyway migrate"
            )
            logger.lifecycle("generateJooq: applied Flyway migrations from ${migrationsDir.get()}")

            val configFile = codegenConfigFile.get().asFile
            configFile.parentFile.mkdirs()
            configFile.writeText(codegenXml(jdbcUrl, outputDirectory.absolutePath))
            execJava(
                java,
                listOf("org.jooq.codegen.GenerationTool", configFile.absolutePath),
                "jOOQ code generation"
            )

            val generated = outputDirectory.walkTopDown().filter { it.isFile }.count()
            logger.lifecycle("generateJooq: generated $generated files in $outputDirectory")
        } finally {
            // Stop the instance within this invocation, success or failure.
            val (rmStatus, _) = docker(listOf("rm", "-f", containerName))
            logger.lifecycle("generateJooq: removed $containerName (docker rm exit $rmStatus)")
        }
    }

    /**
     * Polls the container until Docker reports its published port mapping,
     * validates that the mapping is loopback-only (#198), then polls until
     * PostgreSQL answers on it, and returns that instance's JDBC URL — the
     * only URL this task uses.
     *
     * The mapping must be exactly one `127.0.0.1:<port>` line: once Docker
     * reports a successful, nonempty result, any other output — `0.0.0.0:<port>`,
     * `[::]:<port>`, or several mappings — means the `-p 127.0.0.1::5432`
     * publication did not take effect, and generation fails instead of
     * connecting to a database the whole network can reach. An unavailable
     * mapping (no successful result yet) keeps polling until the deadline.
     *
     * `-h 127.0.0.1` forces the probe over TCP for the same reason the
     * compose.yaml healthcheck does: a fresh volume's entrypoint briefly runs
     * a Unix-socket-only bootstrap server that `pg_isready` alone would
     * report as ready.
     */
    private fun waitUntilReady(containerName: String): String {
        val deadline = System.currentTimeMillis() + 180_000
        var port = ""
        while (port.isEmpty()) {
            val (portStatus, portOutput) = docker(listOf("port", containerName, "5432/tcp"), captureStdout = true)
            if (portStatus == 0 && portOutput.isNotEmpty()) {
                val mapping = loopbackPortMapping.matchEntire(portOutput)
                check(mapping != null) {
                    "Disposable $containerName is published at \"$portOutput\", " +
                        "not a single 127.0.0.1:<port> mapping"
                }
                val mappedPort = mapping.groupValues[1]
                check(mappedPort.toInt() in 1..65535) {
                    "Disposable $containerName published port $mappedPort, which is not a TCP port"
                }
                port = mappedPort
            } else {
                check(System.currentTimeMillis() < deadline) {
                    "Disposable PostgreSQL $containerName did not become ready: $lastErrorOutput"
                }
                Thread.sleep(1000)
            }
        }
        logger.lifecycle("generateJooq: verified PostgreSQL mapping 127.0.0.1:$port")

        while (true) {
            val (readyStatus, _) = docker(
                listOf(
                    "exec", containerName,
                    "pg_isready", "-h", "127.0.0.1", "-U", "phrasematch", "-d", "phrasematch",
                )
            )
            if (readyStatus == 0) {
                return "jdbc:postgresql://127.0.0.1:$port/phrasematch"
            }
            check(System.currentTimeMillis() < deadline) {
                "Disposable PostgreSQL $containerName did not become ready: $lastErrorOutput"
            }
            Thread.sleep(1000)
        }
    }

    private fun execJava(java: String, args: List<String>, what: String) {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = execOperations.exec {
            commandLine(listOf(java, "-cp", generatorClasspath.asPath) + args)
            standardOutput = stdout
            errorOutput = stderr
            isIgnoreExitValue = true
        }
        check(result.exitValue == 0) {
            "$what failed (exit ${result.exitValue}):\n${stdout.toString(Charsets.UTF_8)}\n" +
                stderr.toString(Charsets.UTF_8)
        }
    }

    /**
     * The jOOQ codegen configuration for one run. `<jdbc>` belongs at the
     * configuration level in the 3.19 schema; the database element carries
     * the Flyway bookkeeping table and the pgvector extension's function
     * overload set as exclusions, so the generated package models the
     * application's two tables and nothing else.
     */
    private fun codegenXml(jdbcUrl: String, targetDirectory: String): String =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <configuration>
            <jdbc>
                <url>$jdbcUrl</url>
                <user>phrasematch</user>
                <password>phrasematch</password>
            </jdbc>
            <generator>
                <database>
                    <name>org.jooq.meta.postgres.PostgresDatabase</name>
                    <inputSchema>public</inputSchema>
                    <outputSchemaToDefault>true</outputSchemaToDefault>
                    <excludes>flyway_schema_history</excludes>
                    <includeRoutines>false</includeRoutines>
                </database>
                <target>
                    <packageName>app.phrasematch.storage.jooq</packageName>
                    <directory>$targetDirectory</directory>
                </target>
            </generator>
        </configuration>
        """.trimIndent() + "\n"
}

val generateJooq: TaskProvider<GenerateJooqTask> = tasks.register("generateJooq", GenerateJooqTask::class.java) {
    group = "build"
    description = "Generates app.phrasematch.storage.jooq from a disposable migrated PostgreSQL (#147)."
    generatorClasspath.from(jooqGenerator)
    migrationsDir.set(project.layout.projectDirectory.dir("src/main/resources/db/migration"))
    composeFile.set(rootDir.parentFile.resolve("compose.yaml"))
    outputDir.set(project.layout.buildDirectory.dir("generated-src/jooq"))
    codegenConfigFile.set(project.layout.buildDirectory.file("tmp/generateJooq/jooq-codegen.xml"))
}

// The generated sources are part of the main source set, so the first build
// path that compiles a generated-model consumer — the Kotlin and Java
// compilations of the main source set — regenerates them first. Runtime
// datasource properties stay out of this: only the disposable instance's
// URL reaches the generator.
sourceSets.named("main") {
    java.srcDir(project.layout.buildDirectory.dir("generated-src/jooq"))
}
tasks.named("compileKotlin") { dependsOn(generateJooq) }
tasks.named("compileJava") { dependsOn(generateJooq) }

// The shared contract lives at the repository root, one level above this
// Gradle root (backend/). Package the content schema and the fixtures under
// classpath `contract/` so the JVM validates against the same documents the
// Node contract tests use.
val contractDir: File = rootDir.parentFile.resolve("contract")

tasks.processResources {
    from(contractDir.resolve("card-content.schema.json")) {
        into("contract")
    }
    // #353: the projection schema the sense-navigation route serves is
    // packaged beside the card schema, so the backend tests validate real
    // responses against the same published document the Node contract
    // tests use.
    from(contractDir.resolve("mvp/counterpart-projection.schema.json")) {
        into("contract/mvp")
    }
    from(contractDir.resolve("fixtures")) {
        into("contract/fixtures")
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
        javaParameters = true
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Testcontainers keeps its own defaults everywhere except the one setup
    // that needs help: Docker on Maxim's Mac is Rancher Desktop, whose socket
    // is not the default /var/run/docker.sock, and ~/.testcontainers.properties
    // may not be written here. So DOCKER_HOST is pointed at the Rancher socket
    // only when nothing set it externally and that socket is actually present;
    // a default-socket Docker, a CI daemon, or an exported DOCKER_HOST keeps
    // the normal Testcontainers configuration, Ryuk the reaper included. The
    // Ryuk override rides along because it exists for this host: its image set
    // has no pinned ryuk for this Testcontainers version, and Testcontainers'
    // own JVM shutdown hook already stops the containers this suite starts.
    val rancherSocket = File("/Users/max/.rd/docker.sock")
    if (System.getenv("DOCKER_HOST") == null && rancherSocket.exists()) {
        environment("DOCKER_HOST", "unix://${rancherSocket.absolutePath}")
        environment("TESTCONTAINERS_RYUK_DISABLED", "true")
    }

    // #208: one reviewer-readable result line per executed case, in the
    // "<class> > <method> PASSED|FAILED|SKIPPED" format, with the nested
    // suite identity preserved ("LookupControllerTest$ReviewedOnlyMode > …").
    // Gradle's default plain-console output names no passing case, and a
    // testLogging events stream would print a second result beside this
    // listener, so this listener is the only per-case output. The JUnit
    // Platform reports a nested class's binary name in className
    // ("app.phrasematch.http.LookupControllerTest$ReviewedOnlyMode");
    // dropping the package keeps the "$" nested identity intact.
    val taskLogger = logger
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) = Unit
        override fun afterSuite(suite: TestDescriptor, result: TestResult) = Unit
        override fun beforeTest(test: TestDescriptor) = Unit
        override fun afterTest(test: TestDescriptor, result: TestResult) {
            val outcome = when (result.resultType) {
                TestResult.ResultType.SUCCESS -> "PASSED"
                TestResult.ResultType.FAILURE -> "FAILED"
                TestResult.ResultType.SKIPPED -> "SKIPPED"
            }
            val className = test.className?.substringAfterLast('.') ?: test.name
            taskLogger.lifecycle("$className > ${test.name} $outcome")
        }
    })
}
