import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.provider.ValueSource
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import java.io.File
import java.util.Properties

// UI-free shared module. Hosts the Compose-free domain/data layer that both the phone
// app (composeApp) and the tvOS app (SharedCore framework) consume — single source of truth.
// Targets mirror composeApp (android + iOS) plus tvOS. No Compose / coil / navigation here.

// Generates the runtime-config classes that the migrated data layer needs, in :shared only, so
// each FQN is produced in exactly one module; composeApp consumes them transitively via
// implementation(projects.shared) and DELETES any stale copy of its own (see
// composeApp/build.gradle.kts). Generated here: core.network.SupabaseConfig,
// core.build.AppVersionConfig / AppBuildConfig, features.trakt.TraktConfig,
// features.simkl.SimklConfig, features.mdblist.MdbListConfig, features.debrid.PremiumizeConfig,
// features.player.skip.IntroDbConfig, features.details.ImdbEpisodeRatingsConfig and
// features.tmdb.TmdbConfig. The remaining feature configs (community) stay in composeApp.
abstract class GenerateSharedRuntimeConfigsTask : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Input
    abstract val appVersionName: Property<String>

    @get:Input
    abstract val appVersionCode: Property<Int>

    @get:Input
    abstract val supabaseUrl: Property<String>

    @get:Input
    abstract val supabaseAnonKey: Property<String>

    @get:Input
    abstract val supabaseFallbackUrl: Property<String>

    @get:Input
    abstract val debugBuild: Property<Boolean>

    @get:Input
    abstract val traktClientId: Property<String>

    @get:Input
    abstract val traktClientSecret: Property<String>

    @get:Input
    abstract val traktRedirectUri: Property<String>

    @get:Input
    abstract val simklClientId: Property<String>

    @get:Input
    abstract val simklAppName: Property<String>

    @get:Input
    abstract val mdbListClientId: Property<String>

    @get:Input
    abstract val premiumizeClientId: Property<String>

    @get:Input
    abstract val introDbUrl: Property<String>

    @get:Input
    abstract val imdbRatingsBaseUrl: Property<String>

    @get:Input
    abstract val tmdbApiKey: Property<String>

    @TaskAction
    fun generate() {
        val outDir = outputDir.get().asFile
        if (tmdbApiKey.get().isBlank()) {
            logger.warn(
                "TMDB_API_KEY is blank — TmdbConfig.API_KEY will be empty and every TMDB call " +
                    "will fail. Set TMDB_API_KEY in local.properties (or the environment)."
            )
        }
        outDir.resolve("com/nuvio/app/core/network").apply {
            mkdirs()
            resolve("SupabaseConfig.kt").writeText(
                """
                |package com.nuvio.app.core.network
                |
                |object SupabaseConfig {
                |    const val URL = "${supabaseUrl.get()}"
                |    const val ANON_KEY = "${supabaseAnonKey.get()}"
                |    const val FALLBACK_URL = "${supabaseFallbackUrl.get()}"
                |}
                """.trimMargin()
            )
        }
        outDir.resolve("com/nuvio/app/core/build").apply {
            mkdirs()
            resolve("AppVersionConfig.kt").writeText(
                """
                |package com.nuvio.app.core.build
                |
                |object AppVersionConfig {
                |    const val VERSION_NAME = "${appVersionName.get()}"
                |    const val VERSION_CODE = ${appVersionCode.get()}
                |}
                """.trimMargin()
            )
            resolve("AppBuildConfig.kt").writeText(
                """
                |package com.nuvio.app.core.build
                |
                |object AppBuildConfig {
                |    const val IS_DEBUG_BUILD = ${debugBuild.get()}
                |}
                """.trimMargin()
            )
        }
        outDir.resolve("com/nuvio/app/features/trakt").apply {
            mkdirs()
            resolve("TraktConfig.kt").writeText(
                """
                |package com.nuvio.app.features.trakt
                |
                |object TraktConfig {
                |    const val CLIENT_ID = "${traktClientId.get()}"
                |    const val CLIENT_SECRET = "${traktClientSecret.get()}"
                |    const val REDIRECT_URI = "${traktRedirectUri.get()}"
                |}
                """.trimMargin()
            )
        }
        // Upstream 60ee0160: the TMDB key is bundled at build time instead of typed in by the
        // user. Generated in :shared (not composeApp, which deletes its stale copy) because the
        // whole features/tmdb package lives here.
        outDir.resolve("com/nuvio/app/features/tmdb").apply {
            mkdirs()
            resolve("TmdbConfig.kt").writeText(
                """
                |package com.nuvio.app.features.tmdb
                |
                |object TmdbConfig {
                |    const val API_KEY = "${tmdbApiKey.get()}"
                |}
                """.trimMargin()
            )
        }
        // Fork: no REDIRECT_URI. tvOS authenticates Simkl through the PIN flow (see
        // SimklAuthRepository), which takes a client id and nothing else — upstream's
        // SIMKL_REDIRECT_URI belongs to the redirect-OAuth flow the fork does not run.
        outDir.resolve("com/nuvio/app/features/simkl").apply {
            mkdirs()
            resolve("SimklConfig.kt").writeText(
                """
                |package com.nuvio.app.features.simkl
                |
                |object SimklConfig {
                |    const val CLIENT_ID = "${simklClientId.get()}"
                |    const val APP_NAME = "${simklAppName.get()}"
                |}
                """.trimMargin()
            )
        }
        // Upstream 8fe994bd: MDBList account device-flow client id. Upstream's first cut shipped a
        // hard-coded default client id; its 550f6f04 merge (2026-09-21) replaced that default with
        // "" so the id now has to come from local.properties / the environment. Mirrored: no
        // default. A blank id makes MdbListAuthRepository.hasRequiredCredentials() false.
        outDir.resolve("com/nuvio/app/features/mdblist").apply {
            mkdirs()
            resolve("MdbListConfig.kt").writeText(
                """
                |package com.nuvio.app.features.mdblist
                |
                |object MdbListConfig {
                |    const val CLIENT_ID = "${mdbListClientId.get()}"
                |}
                """.trimMargin()
            )
        }
        outDir.resolve("com/nuvio/app/features/debrid").apply {
            mkdirs()
            resolve("PremiumizeConfig.kt").writeText(
                """
                |package com.nuvio.app.features.debrid
                |
                |object PremiumizeConfig {
                |    const val CLIENT_ID = "${premiumizeClientId.get()}"
                |}
                """.trimMargin()
            )
        }
        outDir.resolve("com/nuvio/app/features/player/skip").apply {
            mkdirs()
            resolve("IntroDbConfig.kt").writeText(
                """
                |package com.nuvio.app.features.player.skip
                |
                |object IntroDbConfig {
                |    const val URL = "${introDbUrl.get()}"
                |}
                """.trimMargin()
            )
        }
        outDir.resolve("com/nuvio/app/features/details").apply {
            mkdirs()
            resolve("ImdbEpisodeRatingsConfig.kt").writeText(
                """
                |package com.nuvio.app.features.details
                |
                |object ImdbEpisodeRatingsConfig {
                |    const val IMDB_RATINGS_API_BASE_URL = "${imdbRatingsBaseUrl.get()}"
                |}
                """.trimMargin()
            )
        }
    }
}

fun readXcconfigValue(file: File, key: String): String? {
    if (!file.exists()) return null
    return file.readLines()
        .asSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
        .map { line ->
            val separatorIndex = line.indexOf('=')
            line.substring(0, separatorIndex).trim() to line.substring(separatorIndex + 1).trim()
        }
        .firstOrNull { (entryKey, _) -> entryKey == key }
        ?.second
}

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinxSerialization)
}

// ---- runtime-config inputs (mirrors composeApp; reads the same root sources) ----
val sharedGeneratedConfigDir = layout.buildDirectory.dir("generated/runtime-config/kotlin")

val sharedRuntimeProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

fun sharedRuntimeConfigValue(key: String, fallback: String = ""): String =
    sharedRuntimeProps.getProperty(key)?.trim()?.takeIf { it.isNotBlank() }
        ?: providers.environmentVariable(key).orNull?.trim()?.takeIf { it.isNotBlank() }
        ?: fallback

fun sharedBooleanConfigValue(key: String): Boolean? =
    (sharedRuntimeProps.getProperty(key)
        ?: providers.environmentVariable(key).orNull
        ?: providers.gradleProperty(key).orNull)
        ?.trim()
        ?.lowercase()
        ?.let { value ->
            when (value) {
                "1", "true", "yes", "y", "debug" -> true
                "0", "false", "no", "n", "release" -> false
                else -> null
            }
        }

val sharedVersionConfigFile = rootProject.file("iosApp/Configuration/Version.xcconfig")
val sharedAppVersionName = readXcconfigValue(sharedVersionConfigFile, "MARKETING_VERSION")
    ?: error("MARKETING_VERSION is missing from ${sharedVersionConfigFile.path}")
val sharedAppVersionCode = readXcconfigValue(sharedVersionConfigFile, "CURRENT_PROJECT_VERSION")
    ?.toIntOrNull()
    ?: error("CURRENT_PROJECT_VERSION is missing or invalid in ${sharedVersionConfigFile.path}")

val sharedInferredDebugBuild = gradle.startParameter.taskNames.any { "debug" in it.lowercase() } ||
    providers.environmentVariable("CONFIGURATION").orNull?.trim()?.lowercase() == "debug" ||
    providers.environmentVariable("KOTLIN_FRAMEWORK_BUILD_TYPE").orNull?.trim()?.lowercase() == "debug"
val sharedIsDebugBuild = sharedBooleanConfigValue("NUVIO_DEBUG_BUILD")
    ?: sharedBooleanConfigValue("nuvio.debugBuild")
    ?: sharedInferredDebugBuild

val generateSharedRuntimeConfigs = tasks.register<GenerateSharedRuntimeConfigsTask>("generateSharedRuntimeConfigs") {
    outputDir.set(sharedGeneratedConfigDir)
    appVersionName.set(sharedAppVersionName)
    appVersionCode.set(sharedAppVersionCode)
    // Primary URL/key: accept both the fork's historical SUPABASE_* keys and upstream's
    // NUVIO_SUPABASE_* names so existing local.properties keep working after the
    // upstream runtime-config refactor (switchdb revert).
    supabaseUrl.set(
        sharedRuntimeConfigValue("SUPABASE_URL").ifBlank { sharedRuntimeConfigValue("NUVIO_SUPABASE_URL") }
    )
    supabaseAnonKey.set(
        sharedRuntimeConfigValue("SUPABASE_ANON_KEY").ifBlank { sharedRuntimeConfigValue("NUVIO_SUPABASE_ANON_KEY") }
    )
    supabaseFallbackUrl.set(
        sharedRuntimeConfigValue("NUVIO_SUPABASE_FALLBACK_URL").ifBlank { sharedRuntimeConfigValue("SUPABASE_FALLBACK_URL") }
    )
    debugBuild.set(sharedIsDebugBuild)
    traktClientId.set(sharedRuntimeConfigValue("TRAKT_CLIENT_ID"))
    traktClientSecret.set(sharedRuntimeConfigValue("TRAKT_CLIENT_SECRET"))
    traktRedirectUri.set(sharedRuntimeConfigValue("TRAKT_REDIRECT_URI", "nuvio://auth/trakt"))
    simklClientId.set(sharedRuntimeConfigValue("SIMKL_CLIENT_ID"))
    simklAppName.set(sharedRuntimeConfigValue("SIMKL_APP_NAME", "nuvio"))
    mdbListClientId.set(sharedRuntimeConfigValue("MDBLIST_CLIENT_ID"))
    premiumizeClientId.set(sharedRuntimeConfigValue("PREMIUMIZE_CLIENT_ID"))
    introDbUrl.set(sharedRuntimeConfigValue("INTRODB_API_URL"))
    imdbRatingsBaseUrl.set(sharedRuntimeConfigValue("IMDB_RATINGS_API_BASE_URL"))
    tmdbApiKey.set(sharedRuntimeConfigValue("TMDB_API_KEY"))
}

tasks.withType<KotlinCompilationTask<*>>().configureEach {
    dependsOn(generateSharedRuntimeConfigs)
}

kotlin {
    android {
        namespace = "com.nuvio.app.shared"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.android.minSdk.get().toInt()
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    // beta.14 Wave 4 / docs/issue-triage-plan-2026-08-21.md §6.1 — lets `commonTest` run as
    // `:shared:jvmTest` on any host (this repo's Apple targets need a macOS simulator to test).
    // jvmMain actuals under src/jvmMain back tests only; neither app ships this target.
    jvm()

    val appleTargets = listOf(
        iosArm64(),
        iosSimulatorArm64(),
        tvosArm64(),
        tvosSimulatorArm64(),
    )

    appleTargets.forEach { target ->
        target.binaries.framework {
            baseName = "SharedCore"
            isStatic = true
        }
        // CommonCrypto shim for the tvOS plugin runtime's PluginCrypto (same def as composeApp's
        // iOS targets — CommonCrypto ships in libSystem on tvOS too).
        if (target.name.startsWith("tvos")) {
            target.compilations.getByName("main").cinterops.create("commoncrypto") {
                defFile(project.file("src/nativeInterop/cinterop/commoncrypto.def"))
                compilerOpts("-I${project.projectDir}/src/nativeInterop/cinterop")
            }
        }
    }
    // The cinterop task's up-to-date check tracks only the .def file; headers pulled in via
    // `compilerOpts -I` are invisible to Gradle, so a header-only shim change (the 2026-08-30
    // GCM oneshot declarations) left every not-cleanly-rebuilt target on a STALE klib —
    // "Unresolved reference 'CCCryptorGCMOneshotEncrypt'" on whichever slice hadn't re-run
    // cinterop, while freshly-built slices were green. Declaring the shim as an explicit task
    // input makes a header edit invalidate every target's cinterop the normal way.
    project.tasks.matching { it.name.startsWith("cinteropCommoncrypto") }.configureEach {
        inputs.file(project.file("src/nativeInterop/cinterop/commoncrypto_shim.h"))
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(sharedGeneratedConfigDir)
            dependencies {
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.atomicfu)
                implementation(libs.kermit)
                // Supabase api-exposes ktor-client-core + kotlinx-coroutines-core transitively
                // (same as composeApp, which has no explicit coroutines/ktor-core alias either).
                // `api` so public signatures (SupabaseClient, Flow<…>) resolve for composeApp.
                api(libs.supabase.postgrest)
                api(libs.supabase.auth)
                api(libs.supabase.functions)
            }
        }
        // Default hierarchy template (Kotlin 2.x) creates `appleMain` as the parent of
        // iosMain + tvosMain — the SyncBackendStorage apple actual will live here later.
        appleMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        // JS plugin runtime (tvOS only — iOS/Android get it from composeApp's flavor source
        // sets). quickjs-kt 1.0.5-tvos is the local fork with tvOS targets: see the top-level
        // repo's scaffolding/quickjs-kt-tvos.patch + build-quickjs-tvos.sh → mavenLocal.
        tvosMain.dependencies {
            implementation("io.github.dokar3:quickjs-kt:1.0.5-tvos")
            implementation(libs.ksoup)
        }
        androidMain.dependencies {
            // Upstream's catalog dropped ktor-client-android; okhttp is the Android engine now.
            implementation(libs.ktor.client.okhttp)
            // AddonPlatform.android uses okhttp + IPv4FirstDns directly (matches composeApp).
            implementation("com.squareup.okhttp3:okhttp:4.12.0")
        }
        // kotlin-test (as composeApp) plus upstream's coroutines-test. Runs via the
        // native test tasks (:shared:iosSimulatorArm64Test / :shared:tvosSimulatorArm64Test, need
        // a macOS simulator host) and, since the jvm() target above, :shared:jvmTest on any host.
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            // Upstream 8fe994bd: the MDBList auth/account tests use runTest / virtual time. Same
            // inline coordinate upstream uses, so gradle/libs.versions.toml stays byte-identical
            // to upstream's catalog.
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:${libs.versions.kotlinx.coroutines.get()}")
            // Scope identity W3a: SessionBoundRpcTransportTest records the library's own request on a
            // MockEngine (inline coordinate, as above, so the catalog stays byte-identical to upstream's).
            implementation("io.ktor:ktor-client-mock:${libs.versions.ktor.get()}")
        }
        // JUnit runner for kotlin-test on the jvm target (jvmMain itself needs no extra deps —
        // its actuals are plain java.* / java.time.* / java.net.*, see src/jvmMain).
        jvmTest.dependencies {
            implementation(libs.kotlin.testJunit)
        }
    }
}

// O1a (test-only): ComposeSelectionWriteTest drives profile selections through the base-mode fan-out,
// which starts process-wide observers with no stop (LibraryRepository's connection observer among
// them), so it runs in its own JVM and no later class inherits them. `jvmTest` is finalized by it, so
// the gate command is unchanged and a failure here fails the build; its JUnit XML is written under
// jvmTest's results folder (subfolder `isolated`), which the gate script counts recursively.
val composeIsolatedTestClass = "com.nuvio.app.core.sync.ComposeSelectionWriteTest"
val jvmTestTask = tasks.named<Test>("jvmTest")
val jvmTestComposeIsolated = tasks.register<Test>("jvmTestComposeIsolated") {
    description = "Runs $composeIsolatedTestClass in its own JVM (O1a test isolation)."
    group = "verification"
    testClassesDirs = files(jvmTestTask.map { it.testClassesDirs })
    classpath = files(jvmTestTask.map { it.classpath })
    filter.includeTestsMatching(composeIsolatedTestClass)
    // A subfolder: a Test task empties its own XML folder, so sharing jvmTest's would erase its results.
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/jvmTest/isolated"))
    reports.html.required.set(false)
    outputs.upToDateWhen { false }
    mustRunAfter(jvmTestTask)
}
jvmTestTask.configure {
    filter.excludeTestsMatching(composeIsolatedTestClass)
    finalizedBy(jvmTestComposeIsolated)
}

// O2 B1b (test-only): the classes that sign trackers in against a fake tracker edge (FakeTraktHttps or
// B1bTrackerRig) and then assert on that edge's requests or a tracker store's slot. LibraryRepository's
// process-wide observers, once any earlier class starts them, rerun on every later sign-in change: a
// Trakt library refresh sends GET /users/me/lists to the next class's fake, and a connected-provider
// read moves MDBList's store back to the active slot under a test that set it apart (the A8C5 gate,
// 12-22). Each of these classes runs in a fresh JVM (forkEvery = 1), so none inherits another class's
// observers. `jvmTest` is finalized by it, as with jvmTestComposeIsolated; XML under jvmTest's results
// folder (subfolder `isolated-tracker-edge`). Single classes: `:shared:jvmTestTrackerEdgeIsolated --tests …`.
//
// Selected by rule, at file level (row JA = A, 12-22): every jvmTest source file whose text names
// FakeTraktHttps or B1bTrackerRig, comments and strings included (a mention only costs a JVM). The two
// files that define the fakes are left out while they hold no `@Test`. A file's class is the one its
// path names (package folders + file name, the Kotlin convention); the task fails before running if
// that class is missing. Known limits: a test class in an unselected file that inherits its tests from
// a selected base, and a second, differently named test class inside a selected file, still run in
// jvmTest's shared JVM. The mutation runner (o1b/mutate.py) reads the same rule.
// A ValueSource, not a walk in the script body: Gradle re-runs `obtain()` before reusing a configuration
// cache entry and reconfigures when the list differs, while a plain directory walk is not tracked as a
// configuration input (Codex r5: a new test file was missed on a cache reuse).
abstract class TrackerEdgeSelection : ValueSource<List<String>, TrackerEdgeSelection.Params> {
    interface Params : ValueSourceParameters {
        val root: DirectoryProperty
    }

    override fun obtain(): List<String> {
        val root = parameters.root.get().asFile
        val fakeDefinitions = setOf(
            "com/nuvio/app/features/watchstate/FakeTraktHttps.kt",
            "com/nuvio/app/features/watchstate/B1bTrackerRig.kt",
        )
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .mapNotNull { file ->
                val path = file.relativeTo(root).invariantSeparatorsPath
                val text = file.readText()
                val usesFake = text.contains("FakeTraktHttps") || text.contains("B1bTrackerRig")
                val definitionOnly = path in fakeDefinitions && !text.contains("@Test")
                if (usesFake && !definitionOnly) path.removeSuffix(".kt").replace('/', '.') else null
            }
            .sorted()
            .toList()
    }
}
val trackerEdgeTestClasses: List<String> = providers.of(TrackerEdgeSelection::class) {
    parameters.root.set(layout.projectDirectory.dir("src/jvmTest/kotlin"))
}.get()
val jvmTestTrackerEdgeIsolated = tasks.register<Test>("jvmTestTrackerEdgeIsolated") {
    description = "Runs the fake-tracker-edge classes, each in its own JVM (O2 B1b test isolation)."
    group = "verification"
    // The task's own file collections (built by the test compile), not `files(jvmTestTask.map { … })`:
    // a provider mapped from the task carries a dependency on jvmTest itself, so a single-class run
    // here would run the whole jvmTest suite first.
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    trackerEdgeTestClasses.forEach { filter.includeTestsMatching(it) }
    forkEvery = 1
    val selected = trackerEdgeTestClasses
    val classDirs = testClassesDirs
    doFirst {
        // A selected file whose path does not name a compiled class would otherwise run nowhere isolated.
        val missing = selected.filter { fqn ->
            val rel = fqn.replace('.', '/') + ".class"
            classDirs.files.none { File(it, rel).isFile }
        }
        if (missing.isNotEmpty()) {
            throw GradleException("jvmTestTrackerEdgeIsolated: no compiled class at the path of $missing")
        }
    }
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/jvmTest/isolated-tracker-edge"))
    reports.html.required.set(false)
    outputs.upToDateWhen { false }
    mustRunAfter(jvmTestTask, jvmTestComposeIsolated)
}
jvmTestTask.configure {
    trackerEdgeTestClasses.forEach { filter.excludeTestsMatching(it) }
    finalizedBy(jvmTestTrackerEdgeIsolated)
}

// O2 B1a (docs/batch-open-reports-spec-o2.md 2.6.2, I9; fork-only): the compile-fail harness. Each
// sample in compile-fail/trakt is one direct form of a current-profile Trakt read; compiled against
// the jvm main classes (as a friend, so `internal` is visible and only the guard can refuse it), each
// must fail with exactly one error naming its guard (the sample's `// expect:` line). The control
// sample, the owner-bound form, must compile, so a broken classpath cannot pass the harness.
// `jvmTest` is finalized by it, so the gate command is unchanged.
val traktCompileFailCompiler: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = true
}
dependencies {
    traktCompileFailCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
}
val traktCompileFail = tasks.register("traktCompileFail") {
    description = "Checks that the four direct current-profile Trakt reads do not compile (O2 B1a, I9)."
    group = "verification"
    dependsOn("compileKotlinJvm")
    val samplesDir = layout.projectDirectory.dir("compile-fail/trakt")
    val mainClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
    val workDir = layout.buildDirectory.dir("compile-fail/trakt")
    val compilerJars: FileCollection = traktCompileFailCompiler
    val compileJars: FileCollection = configurations.getByName("jvmCompileClasspath")
    val javaHome = System.getProperty("java.home")
    inputs.dir(samplesDir)
    inputs.files(mainClasses)
    outputs.upToDateWhen { false }
    doLast {
        val classes = mainClasses.get().asFile
        val classpath = (listOf(classes) + compileJars.files).joinToString(File.pathSeparator) { it.absolutePath }
        val samples = samplesDir.asFile.listFiles { file -> file.extension == "kt" }.orEmpty().sortedBy { it.name }
        check(samples.size == 5) { "traktCompileFail: expected four samples and the control, found ${samples.map { it.name }}" }
        val failures = mutableListOf<String>()
        for (sample in samples) {
            val expect = sample.readLines().firstOrNull { it.startsWith("// expect:") }?.removePrefix("// expect:")?.trim()
            val out = workDir.get().asFile.resolve(sample.nameWithoutExtension).apply { deleteRecursively(); mkdirs() }
            val process = ProcessBuilder(
                "$javaHome/bin/java", "-Xmx768m", "-cp", compilerJars.files.joinToString(File.pathSeparator) { it.absolutePath },
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect", "-cp", classpath, "-Xfriend-paths=${classes.absolutePath}",
                "-d", out.absolutePath, sample.absolutePath,
            ).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            val errors = text.lines().filter { "error:" in it }
            when {
                expect == null && exit != 0 -> failures += "${sample.name}: the control did not compile:\n$text"
                expect != null && exit == 0 -> failures += "${sample.name}: compiled; expected an error naming '$expect'"
                expect != null && (errors.size != 1 || !errors.single().contains(expect, ignoreCase = true)) ->
                    failures += "${sample.name}: expected exactly one error naming '$expect', got:\n${errors.joinToString("\n")}"
            }
            logger.lifecycle("traktCompileFail ${sample.name}: ${if (expect == null) "control" else "refused"} (exit $exit)")
        }
        if (failures.isNotEmpty()) throw GradleException("traktCompileFail:\n" + failures.joinToString("\n\n"))
    }
}
jvmTestTask.configure { finalizedBy(traktCompileFail) }
