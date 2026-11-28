import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneOffset

plugins {
    kotlin("multiplatform")
    alias(libs.plugins.compose.multiplatform)
    id("com.mikepenz.aboutlibraries.plugin")
    id("mihon.desktop.licenses")
}

pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
pluginManager.apply("org.jetbrains.kotlin.plugin.serialization")

// Android's higher-priority Main factory cannot run against Desktop extension compatibility stubs.
configurations.configureEach {
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-android")
}

// Generate BuildInfo.kt with git commit hash at compile time
val gitHash: String by lazy {
    val stdout = ByteArrayOutputStream()
    exec {
        commandLine("git", "rev-parse", "--short=7", "HEAD")
        standardOutput = stdout
    }
    stdout.toString().trim()
}

val appVersionFile = project.file("src/main/kotlin/mihon/desktop/AppVersion.kt")

fun readAppVersionConstant(name: String): Int {
    val regex = Regex("""const val $name = (\d+)""")
    val text = appVersionFile.readText()
    return regex.find(text)?.groupValues?.get(1)?.toInt()
        ?: error("Unable to read AppVersion.$name from ${appVersionFile.path}")
}

val desktopNativePackageVersion: String by lazy {
    "${readAppVersionConstant("STAGE")}." +
        "${readAppVersionConstant("FEATURE")}." +
        readAppVersionConstant("BUILD")
}

val installerWindowsPublisher = providers.gradleProperty("mihonInstallerWindowsPublisher").getOrElse("")
val installerMacTeamId = providers.gradleProperty("mihonInstallerMacTeamId").getOrElse("")
val nonReleaseBuild = providers.gradleProperty("mihonNonReleaseBuild").map(String::toBoolean).getOrElse(false)
require(installerMacTeamId.isEmpty() || Regex("[A-Z0-9]{10}").matches(installerMacTeamId)) {
    "mihonInstallerMacTeamId must be empty or exactly 10 uppercase ASCII letters or digits"
}

fun String.asKotlinStringLiteral(): String = buildString {
    append('"')
    this@asKotlinStringLiteral.forEach { character ->
        when (character) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '$' -> append("\\\$")
            '\b' -> append("\\b")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            '\u000C' -> append("\\f")
            '\r' -> append("\\r")
            else -> {
                if (character.code < 0x20 || character.code == 0x7F) {
                    append("\\u%04x".format(character.code))
                } else {
                    append(character)
                }
            }
        }
    }
    append('"')
}

val generateBuildInfo = tasks.register("generateBuildInfo") {
    val outputDir = layout.buildDirectory.dir("generated/src/main/kotlin")
    inputs.property("installerWindowsPublisher", installerWindowsPublisher)
    inputs.property("installerMacTeamId", installerMacTeamId)
    inputs.property("nonReleaseBuild", nonReleaseBuild)
    outputs.dir(outputDir)
    // Always re-run so the hash stays fresh
    outputs.upToDateWhen { false }
    doLast {
        val file = outputDir.get().file("mihon/desktop/BuildInfo.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package mihon.desktop
            |
            |object BuildInfo {
            |    const val GIT_HASH = ${gitHash.asKotlinStringLiteral()}
            |    const val INSTALLER_WINDOWS_PUBLISHER = ${installerWindowsPublisher.asKotlinStringLiteral()}
            |    const val INSTALLER_MAC_TEAM_ID = ${installerMacTeamId.asKotlinStringLiteral()}
            |    const val IS_NON_RELEASE_BUILD = $nonReleaseBuild
            |}
            """.trimMargin(),
        )
    }
}

tasks.register("verifyBuildInfoInstallerTrust") {
    group = "verification"
    description = "Verifies installer trust is a declared BuildInfo input and the generated source matches it."
    dependsOn(generateBuildInfo)
    doLast {
        val declaredInputs = generateBuildInfo.get().inputs.properties
        check(declaredInputs["installerWindowsPublisher"] == installerWindowsPublisher) {
            "generateBuildInfo must declare installerWindowsPublisher as a stable task input"
        }
        check(declaredInputs["installerMacTeamId"] == installerMacTeamId) {
            "generateBuildInfo must declare installerMacTeamId as a stable task input"
        }

        val buildInfo = layout.buildDirectory.file(
            "generated/src/main/kotlin/mihon/desktop/BuildInfo.kt",
        ).get().asFile.readText()
        check(
            "const val INSTALLER_WINDOWS_PUBLISHER = ${installerWindowsPublisher.asKotlinStringLiteral()}" in buildInfo,
        ) {
            "generated BuildInfo retained a stale Windows publisher"
        }
        check("const val INSTALLER_MAC_TEAM_ID = ${installerMacTeamId.asKotlinStringLiteral()}" in buildInfo) {
            "generated BuildInfo retained a stale macOS Team ID"
        }
    }
}

kotlin {
    jvm()

    sourceSets {
        val jvmMain by getting {
            kotlin.srcDirs("src/main/kotlin", layout.buildDirectory.dir("generated/src/main/kotlin"))
            resources.srcDirs("src/main/resources")
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(compose.components.uiToolingPreview)
                implementation(androidx.collection)

                implementation(project.dependencies.platform(kotlinx.coroutines.bom))
                implementation(kotlinx.coroutines.core)
                implementation(kotlinx.coroutines.swing)

                // Mihon modules
                implementation(projects.core.common)
                implementation(projects.sourceApi)
                implementation(projects.domain)
                implementation(projects.data)
                implementation(projects.coreMetadata)
                implementation(projects.i18n)
                implementation(projects.presentationTheme)
                implementation(projects.presentationManga)
                implementation(projects.presentationSync)
                implementation(projects.presentationHistory)

                // Network
                implementation(libs.okhttp.core)
                implementation(libs.okhttp.logging)
                implementation(libs.okhttp.brotli)
                implementation(libs.okhttp.dnsoverhttps)
                implementation(libs.okhttp.zstd)

                // Database
                implementation(libs.sqldelight.jvm.driver)

                // DI
                implementation(libs.injekt)
                implementation(libs.jna)
                implementation(libs.jna.platform)

                // Serialization
                implementation(kotlinx.serialization.json)
                implementation(kotlinx.serialization.protobuf)
                // Android supplies org.json to extensions through its platform runtime.
                implementation(libs.json.java)

                // Navigation
                implementation(libs.bundles.voyager)

                // Image loading
                implementation(project.dependencies.platform(libs.coil.bom))
                implementation(libs.coil.core)
                implementation(libs.coil.compose)
                implementation(libs.coil.network.okhttp)
                implementation(libs.bundles.markdown)
                implementation(libs.richeditor.compose)

                // RAR/CBR archive support (RAR4 + RAR5) via 7-Zip JNI bindings
                // sevenzipjbinding = Java API; sevenzipjbinding-all-platforms = native libs
                implementation(libs.commons.compress)
                implementation("net.sf.sevenzipjbinding:sevenzipjbinding:16.02-2.01")
                implementation("net.sf.sevenzipjbinding:sevenzipjbinding-all-platforms:16.02-2.01")

                // File system watching (FSEvents on macOS, inotify on Linux)
                implementation("io.methvin:directory-watcher:0.18.0")

                // Drag-and-drop reordering for LazyColumn (mirrors Android's ItemTouchHelper pattern)
                implementation(libs.reorderable)

                // JavaScript engine (Rhino) for extensions that use JS evaluation
                implementation(libs.rhino)

                // DEX to JVM bytecode conversion (for loading Android extension APKs on desktop)
                implementation(libs.dex.tools)

                // Verify APK signer certificates before converting repository artifacts.
                implementation("com.android.tools.build:apksig:8.13.2")

                // Test HTTP Server (Ktor)
                //
                // The Ktor server stack drags the full Kotlin reflection implementation onto
                // the runtime class path. The navigation library asks the screen model for its
                // qualified name while the first user interface is composed, and with that
                // implementation on the class path the answer deserialises the class metadata
                // and loads several hundred reflection classes. The stack is only used by the
                // test mode server, which does not need the full reflection implementation, so
                // it is kept off the class path.
                listOf(
                    "io.ktor:ktor-server-core:2.3.12",
                    "io.ktor:ktor-server-netty:2.3.12",
                    "io.ktor:ktor-server-cio:2.3.12",
                    "io.ktor:ktor-client-core:2.3.12",
                    "io.ktor:ktor-client-okhttp:2.3.12",
                ).forEach { dependency ->
                    implementation(dependency) {
                        exclude(group = "org.jetbrains.kotlin", module = "kotlin-reflect")
                    }
                }
            }
        }
        val jvmTest by getting {
            kotlin.srcDir("../core/common/src/networkTest/kotlin")
            resources.srcDir(project(":domain").file("src/commonTest/resources"))
            kotlin.srcDirs(
                "src/test/kotlin",
                "../data/src/testFixtures/kotlin",
                "../data/src/syncTestFixtures/kotlin",
                "../data/src/creatorEntryContract/kotlin",
            )
            resources.srcDir("src/test/resources")
            dependencies {
                implementation(libs.bundles.test)
                implementation(kotlinx.coroutines.test)
                implementation(libs.okhttp.core)
                implementation(libs.okhttp.mockwebserver)
                runtimeOnly(libs.junit.platform.launcher)
            }
        }
    }
}

tasks.named("compileKotlinJvm") { dependsOn(generateBuildInfo) }
tasks.named("compileTestKotlinJvm") { dependsOn(generateBuildInfo) }

tasks.withType<Test> {
    systemProperty(
        "ec.future.jar",
        rootProject.file("app-desktop/src/test/resources/extensions/real/ec-coroutines-future.jar").absolutePath,
    )
    val testTempDir = layout.buildDirectory.dir("test-tmp").get().asFile
    val includeLiveNetworkTests = providers.gradleProperty("includeLiveNetworkTests")
        .map(String::toBoolean)
        .getOrElse(false)
    doFirst {
        testTempDir.mkdirs()
    }
    systemProperty("java.io.tmpdir", testTempDir.absolutePath)
    systemProperty("java.awt.headless", "true")
    systemProperty("user.language", "en")
    systemProperty("user.country", "US")
    systemProperty("mihon.test.expectedInstallerWindowsPublisher", installerWindowsPublisher)
    systemProperty("mihon.test.expectedInstallerMacTeamId", installerMacTeamId)
    if (includeLiveNetworkTests) {
        val proxyHost = providers.environmentVariable("MIHON_LIVE_PROXY_HOST").getOrElse("127.0.0.1")
        val proxyPort = providers.environmentVariable("MIHON_LIVE_PROXY_PORT").getOrElse("10808")
        systemProperty("http.proxyHost", proxyHost)
        systemProperty("http.proxyPort", proxyPort)
        systemProperty("https.proxyHost", proxyHost)
        systemProperty("https.proxyPort", proxyPort)
        systemProperty("http.nonProxyHosts", "localhost|127.*|[::1]")
    }
    useJUnitPlatform {
        val includeIntegrationTests = providers.gradleProperty("includeIntegrationTests")
            .map(String::toBoolean)
            .getOrElse(false)
        if (!includeIntegrationTests) {
            excludeTags("integration")
        }
        if (!includeLiveNetworkTests) {
            excludeTags("live-network")
        }
        val includeNetworkSurveyTests = providers.gradleProperty("includeNetworkSurveyTests")
            .map(String::toBoolean)
            .getOrElse(false)
        if (!includeNetworkSurveyTests) {
            excludeTags("network-survey")
        }
    }
}

val windowsReaderMinizHost = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val macSourceBrowserHost = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
val sourceBrowserAppResources = layout.buildDirectory.dir("generated/source-browser")
val sourceBrowserTestFixtures = layout.buildDirectory.dir("windows-source-browser/test-fixtures")
val buildWindowsSourceBrowser = tasks.register<Exec>("buildWindowsSourceBrowser") {
    group = "build"
    description = "Builds the x64 WebView2 bridge from pinned, verified SDK inputs (no implicit download)."
    onlyIf { windowsReaderMinizHost }
    inputs.dir(layout.projectDirectory.dir("native/windows-source-browser"))
    inputs.file(rootProject.file("scripts/build-windows-source-browser.py"))
    inputs.file(layout.projectDirectory.file("build/webview2-sdk/sdk.zip"))
    val output = sourceBrowserAppResources.map { it.file("windows/mihon-source-browser.dll") }
    outputs.file(output)
    outputs.file(sourceBrowserAppResources.map { it.file("windows/mihon-source-browser.build.json") })
    outputs.file(sourceBrowserAppResources.map { it.file("windows/WebView2-LICENSE.txt") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi1.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("missing-abi.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi2.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi3.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi4.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi5.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi6.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi7.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("abi8-incomplete.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("runtime-missing/mihon-source-browser.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("initialization-error/mihon-source-browser.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("network-fault/mihon-source-browser.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("browser/mihon-source-browser.dll") })
    outputs.file(sourceBrowserTestFixtures.map { it.file("tls-fixture.p12") })
    // Only the opt-in native fixture uses this short-lived, isolated certificate.
    inputs.property("testCertificateDay", LocalDate.now(ZoneOffset.UTC).toString())
    environment("PYTHONUTF8", "1")
    environment("PYTHONIOENCODING", "utf-8")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    workingDir(rootProject.projectDir)
    commandLine(
        "python",
        rootProject.file("scripts/build-windows-source-browser.py"),
        "--output",
        output.get().asFile,
        "--test-fixtures-dir",
        sourceBrowserTestFixtures.get().asFile,
    )
}
val readerMinizAppResources = layout.buildDirectory.dir("generated/reader-miniz-appResources")
val macAppResources = layout.buildDirectory.dir("generated/macos-appResources")
val macSourceBrowserTestResources = layout.buildDirectory.dir("generated/macos-source-browser-test")
fun registerMacSourceBrowser(name: String, output: Provider<RegularFile>, fixtureFlags: List<String>) =
    tasks.register<Exec>(name) {
        onlyIf { macSourceBrowserHost }
        val source = layout.projectDirectory.file("native/macos-source-browser/source_browser.m")
        val jdkIncludes = project.file(System.getProperty("java.home")).resolve("include")
        inputs.file(source)
        inputs.files(jdkIncludes.resolve("jawt.h"), jdkIncludes.resolve("darwin/jawt_md.h"))
        inputs.property("fixtureFlags", fixtureFlags)
        outputs.file(output)
        doFirst { output.get().asFile.parentFile.mkdirs() }
        val baseFlags = listOf(
            "xcrun", "clang", "-dynamiclib", "-fobjc-arc", "-fvisibility=hidden", "-mmacosx-version-min=14.0",
            "-I${jdkIncludes.absolutePath}", "-I${jdkIncludes.resolve("darwin").absolutePath}",
            "-framework", "AppKit", "-framework", "WebKit", "-framework", "QuartzCore",
            "-framework", "Network", "-Wall", "-Werror",
            "-Wl,-install_name,@rpath/libmihon-source-browser.dylib",
            "-o", output.get().asFile, source.asFile,
        )
        commandLine(baseFlags + fixtureFlags)
    }
val buildMacSourceBrowser = registerMacSourceBrowser(
    "buildMacSourceBrowser",
    sourceBrowserAppResources.map { it.file("macos/libmihon-source-browser.dylib") },
    emptyList(),
)
val buildMacSourceBrowserTest = registerMacSourceBrowser(
    "buildMacSourceBrowserTest",
    macSourceBrowserTestResources.map { it.file("libmihon-source-browser.dylib") },
    listOf("-DMIHON_BROWSER_TEST_TLS", "-framework", "Security"),
)
val prepareMacAppResources = tasks.register<Copy>("prepareMacAppResources") {
    onlyIf { macSourceBrowserHost }
    dependsOn(buildMacSourceBrowser)
    from(layout.projectDirectory.dir("src/main/appResources"))
    from(sourceBrowserAppResources) { include("macos/**") }
    into(macAppResources)
}
val buildWindowsReaderMiniz = tasks.register<Exec>("buildWindowsReaderMiniz") {
    group = "build"
    description = "Builds the pinned Windows x64 reader JNI library from vendored sources."
    onlyIf { windowsReaderMinizHost }
    inputs.dir(layout.projectDirectory.dir("native/windows-miniz"))
    inputs.file(rootProject.file("scripts/build-windows-reader-miniz.py"))
    val output = readerMinizAppResources.map { it.file("windows/mihon-reader-miniz.dll") }
    outputs.file(output)
    outputs.file(readerMinizAppResources.map { it.file("windows/mihon-reader-miniz.build.json") })
    outputs.file(readerMinizAppResources.map { it.file("windows/miniz-LICENSE.txt") })
    environment("PYTHONUTF8", "1")
    environment("PYTHONIOENCODING", "utf-8")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    workingDir(rootProject.projectDir)
    commandLine("python", rootProject.file("scripts/build-windows-reader-miniz.py"), "--output", output.get().asFile)
}
val prepareReaderMinizAppResources = tasks.register<Copy>("prepareReaderMinizAppResources") {
    onlyIf { windowsReaderMinizHost }
    // Historical task/directory name; this is the Windows production native resource bundle.
    dependsOn(buildWindowsReaderMiniz, buildWindowsSourceBrowser)
    from(layout.projectDirectory.dir("src/main/appResources"))
    from(sourceBrowserAppResources)
    into(readerMinizAppResources)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach {
    if (windowsReaderMinizHost) dependsOn(prepareReaderMinizAppResources)
    if (macSourceBrowserHost) dependsOn(prepareMacAppResources)
}

val jvmTestTask = tasks.named<Test>("jvmTest")
jvmTestTask {
    if (windowsReaderMinizHost) {
        dependsOn(buildWindowsReaderMiniz)
        systemProperty(
            "compose.application.resources.dir",
            readerMinizAppResources.get().dir("windows").asFile.absolutePath,
        )
    }
    doFirst {
        val main = kotlin.targets.getByName("jvm").compilations.getByName("main")
        val runtimeClasspath = layout.buildDirectory.file("tmp/production-runtime-classpath.txt").get().asFile
        runtimeClasspath.parentFile.mkdirs()
        runtimeClasspath.writeText((main.output.allOutputs + main.runtimeDependencyFiles).asPath, Charsets.UTF_8)
        systemProperty("mihon.test.productionRuntimeClasspathFile", runtimeClasspath.absolutePath)
    }
    useJUnitPlatform {
        excludeTags(
            "final-parity-audit",
            "parity-governance",
            "native-window",
            "real-source-account",
            "android-source-preparation",
        )
    }
}
tasks.register<Test>("realSourceAccountTest") {
    group = "verification"
    description = "Runs explicitly selected immutable source account fixtures in an isolated preference process."
    dependsOn(tasks.named("jvmTestClasses"))
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    // A real source ID must never resolve the ordinary user's Preferences backend.
    systemProperty(
        "java.util.prefs.PreferencesFactory",
        "mihon.desktop.platform.IsolatedDesktopPreferencesFactory",
    )
    if (providers.environmentVariable("ZERO_BROWSER_NATIVE_RESOURCES").isPresent) {
        systemProperty("java.awt.headless", "false")
    }
    useJUnitPlatform {
        includeTags("real-source-account")
    }
}
tasks.register<Test>("prepareAndroidRealSourceAccountFixture") {
    group = "verification"
    description = "Exports pinned APK code and computes JVM frames using only the Android test parent hierarchy."
    dependsOn(tasks.named("jvmTestClasses"), ":app:compileReleaseUnitTestKotlin")
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    systemProperty(
        "java.util.prefs.PreferencesFactory",
        "mihon.desktop.platform.IsolatedDesktopPreferencesFactory",
    )
    doFirst {
        val androidTest = project(":app").tasks.named<Test>("testReleaseUnitTest").get()
        val hierarchy = layout.buildDirectory.file("tmp/sb07-android-parent-classpath.txt").get().asFile
        hierarchy.parentFile.mkdirs()
        hierarchy.writeText(androidTest.classpath.asPath, Charsets.UTF_8)
        systemProperty("mihon.test.androidParentClasspathFile", hierarchy.absolutePath)
    }
    useJUnitPlatform { includeTags("android-source-preparation") }
}
tasks.register<Test>("nativeWindowTest") {
    group = "verification"
    description = "Runs explicitly selected native window integration tests on a graphical desktop."
    dependsOn(tasks.named("jvmTestClasses"))
    if (macSourceBrowserHost && providers.gradleProperty("includeSourceBrowserNative").orNull == "true") {
        dependsOn(buildMacSourceBrowserTest)
        systemProperty("compose.application.resources.dir", macSourceBrowserTestResources.get().asFile.absolutePath)
    }
    if (windowsReaderMinizHost && providers.gradleProperty("includeSourceBrowserNative").orNull == "true") {
        dependsOn(buildWindowsSourceBrowser, prepareReaderMinizAppResources)
        systemProperty(
            "mihon.sourceBrowser.packagedResources.dir",
            readerMinizAppResources.get().dir("windows").asFile.absolutePath,
        )
        systemProperty(
            "mihon.sourceBrowser.resources.dir",
            sourceBrowserAppResources.get().dir("windows").asFile.absolutePath,
        )
        systemProperty("mihon.sourceBrowser.testFixtures.dir", sourceBrowserTestFixtures.get().asFile.absolutePath)
        systemProperty(
            "mihon.sourceBrowser.visibleDiagnostics",
            providers.gradleProperty("sourceBrowserVisibleDiagnostics").getOrElse("false"),
        )
        systemProperty(
            "mihon.sourceBrowser.fixture.root",
            layout.buildDirectory.dir("source-browser-visible").get().asFile.absolutePath,
        )
        providers.gradleProperty("sourceBrowserFixtureId").orNull?.let {
            systemProperty("mihon.sourceBrowser.fixture.id", it)
        }
        systemProperty(
            "mihon.sourceBrowser.holdPageResponse",
            providers.gradleProperty("sourceBrowserHoldPageResponse").getOrElse("false"),
        )
    }
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    doFirst {
        val runtimeClasspath = layout.buildDirectory.file("tmp/source-browser-test-runtime-classpath.txt").get().asFile
        runtimeClasspath.parentFile.mkdirs()
        runtimeClasspath.writeText(classpath.asPath, Charsets.UTF_8)
        systemProperty("mihon.sourceBrowser.testRuntimeClasspathFile", runtimeClasspath.absolutePath)
    }
    systemProperty("java.awt.headless", "false")
    if (providers.gradleProperty("includeSourceBrowserVisibleFixture").orNull == "true") {
        testLogging.showStandardStreams = true
    }
    useJUnitPlatform {
        includeTags("native-window")
        if (providers.gradleProperty("includeSourceBrowserVisibleFixture").orNull != "true") {
            excludeTags("source-browser-visible-fixture")
        }
    }
}

tasks.register<Test>("parityGovernanceCheck") {
    group = "verification"
    description = "Runs explicit roadmap, manifest handoff, and historical parity governance contracts."
    dependsOn(tasks.named("jvmTestClasses"))
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    useJUnitPlatform {
        includeTags("parity-governance")
    }
}
tasks.register<Test>("finalParityAudit") {
    group = "verification"
    description = "Runs the explicit 64-capability final parity closure gate."
    dependsOn(tasks.named("jvmTestClasses"))
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    useJUnitPlatform {
        includeTags("final-parity-audit")
    }
    testLogging {
        events("failed", "standardOut")
        showStandardStreams = true
    }
}

evaluationDependsOn(":domain")
evaluationDependsOn(":data")
val domainJvmTestTask = project(":domain").tasks.named<Test>("jvmTest")
val dataJvmTestTask = project(":data").tasks.named<Test>("jvmTest")
tasks.register<Test>("task2ParityVerification") {
    group = "verification"
    description = "Runs Task 2 provenance plus its selected Desktop, domain, and data production behavior tests."
    dependsOn(tasks.named("jvmTestClasses"), ":domain:jvmTestClasses", ":data:jvmTestClasses")
    testClassesDirs = files(
        jvmTestTask.get().testClassesDirs,
        domainJvmTestTask.get().testClassesDirs,
        dataJvmTestTask.get().testClassesDirs,
    )
    classpath = files(
        jvmTestTask.get().classpath,
        domainJvmTestTask.get().classpath,
        dataJvmTestTask.get().classpath,
    )
    filter {
        listOf(
            "mihon.desktop.CrashHandlerTest",
            "mihon.desktop.di.DesktopDiWiringTest",
            "mihon.desktop.domain.DesktopSystemNotifierTest",
            "mihon.desktop.domain.LibraryUpdateRecoveryIntegrationTest",
            "mihon.desktop.parity.DesktopProductCapabilityContractTest",
            "mihon.desktop.reader.DesktopReaderUnifiedImageMemoryAuthorityTest",
            "mihon.desktop.reader.SkiaImageDecoderTest",
            "mihon.desktop.task.DesktopTaskSchedulerIntegrationTest",
            "mihon.desktop.ui.library.LibraryCategoryBehaviorTest",
            "mihon.desktop.ui.library.LibraryPageCompositionTest",
            "mihon.desktop.ui.library.LibraryParityIntegrationTest",
            "mihon.desktop.ui.library.LibraryScreenModelTest",
            "mihon.desktop.ui.library.MangaDetailScreenModelTest",
            "mihon.domain.reader.ReaderParityContractTest",
            "mihon.domain.task.BackgroundTaskContractTest",
            "tachiyomi.data.manga.MangaRepositoryMembershipIntegrationTest",
            "tachiyomi.domain.library.interactor.EvaluateLibraryTest",
            "tachiyomi.domain.manga.interactor.UpdateLibraryMembershipTest",
        ).forEach(::includeTestsMatching)
    }
    useJUnitPlatform {
        excludeTags("final-parity-audit", "integration", "live-network", "network-survey")
    }
}

tasks.register<Test>("task3ParityVerification") {
    group = "verification"
    description = "Runs Task 3 provenance plus its selected Desktop and domain production behavior tests."
    dependsOn(tasks.named("jvmTestClasses"), ":domain:jvmTestClasses")
    testClassesDirs = files(
        jvmTestTask.get().testClassesDirs,
        domainJvmTestTask.get().testClassesDirs,
    )
    classpath = files(
        jvmTestTask.get().classpath,
        domainJvmTestTask.get().classpath,
    )
    filter {
        listOf(
            "mihon.desktop.domain.ReaderProgressTrackerIntegrationTest",
            "mihon.desktop.domain.ReaderProgressTrackerTest",
            "mihon.desktop.parity.DesktopProductCapabilityContractTest",
            "mihon.desktop.reader.DesktopReaderUnifiedImageMemoryAuthorityTest",
            "mihon.desktop.reader.ReaderSettingsModelsTest",
            "mihon.desktop.reader.SkiaImageDecoderTest",
            "mihon.desktop.ui.library.MangaCoverAdapterTest",
            "mihon.desktop.ui.library.MangaDetailScreenModelTest",
            "mihon.desktop.ui.reader.DesktopReaderChapterTransitionIntegrationTest",
            "mihon.desktop.ui.reader.DesktopReaderProductRegressionTest",
            "mihon.desktop.ui.reader.ReaderColorMatrixTest",
            "mihon.desktop.ui.reader.ReaderKeyboardNavigationPositionTest",
            "mihon.desktop.ui.reader.ReaderScreenModelTest",
            "mihon.desktop.ui.reader.TapZoneTest",
            "mihon.domain.reader.ReaderParityContractTest",
            "tachiyomi.domain.chapter.interactor.BatchUpdateChaptersTest",
            "tachiyomi.domain.manga.interactor.UpdateCustomCoverTest",
        ).forEach(::includeTestsMatching)
    }
    useJUnitPlatform {
        excludeTags("final-parity-audit", "integration", "live-network", "network-survey")
    }
}

tasks.register<Test>("task4ParityVerification") {
    group = "verification"
    description = "Runs Task 4 provenance plus its selected Desktop and domain production behavior tests."
    dependsOn(tasks.named("jvmTestClasses"), ":domain:jvmTestClasses")
    testClassesDirs = files(
        jvmTestTask.get().testClassesDirs,
        domainJvmTestTask.get().testClassesDirs,
    )
    classpath = files(
        jvmTestTask.get().classpath,
        domainJvmTestTask.get().classpath,
    )
    filter {
        listOf(
            "mihon.desktop.di.DesktopDiWiringTest",
            "mihon.desktop.domain.FilterChaptersForDownloadIntegrationTest",
            "mihon.desktop.domain.LibraryUpdateRecoveryIntegrationTest",
            "mihon.desktop.domain.LibraryUpdateSchedulerTest",
            "mihon.desktop.download.DownloadManagerReactivityTest",
            "mihon.desktop.history.HistoryScreenModelTest",
            "mihon.desktop.parity.DesktopProductCapabilityContractTest",
            "mihon.desktop.reader.ReaderNavigatorTest",
            "mihon.desktop.ui.download.DownloadQueueSourceGroupingWiringTest",
            "mihon.desktop.ui.more.StatsScreenModelTest",
            "mihon.desktop.updates.UpdatesScreenModelTest",
            "mihon.domain.download.DownloadQueueStateMachineTest",
            "mihon.domain.reader.ReaderParityContractTest",
            "tachiyomi.domain.library.interactor.AggregateLibraryStatsTest",
        ).forEach(::includeTestsMatching)
    }
    useJUnitPlatform {
        excludeTags("final-parity-audit", "integration", "live-network", "network-survey")
    }
}

tasks.register<Test>("task5ParityVerification") {
    group = "verification"
    description =
        "Runs Task 5 provenance, historical backup fixtures, maintenance, architecture, and compatibility tests."
    dependsOn(tasks.named("jvmTestClasses"), ":data:jvmTestClasses")
    testClassesDirs = files(
        jvmTestTask.get().testClassesDirs,
        dataJvmTestTask.get().testClassesDirs,
    )
    classpath = files(
        jvmTestTask.get().classpath,
        dataJvmTestTask.get().classpath,
    )
    filter {
        listOf(
            "mihon.desktop.architecture.DesktopArchitectureGuardTest",
            "mihon.desktop.backup.AutoBackupSchedulerTest",
            "mihon.desktop.backup.BackupWorkflowIntegrationTest",
            "mihon.desktop.backup.DesktopBackupCompatibilityTest",
            "mihon.desktop.backup.DesktopBackupCreatorTest",
            "mihon.desktop.backup.DesktopBackupRestorerTest",
            "mihon.desktop.compat.AndroidCompatTest",
            "mihon.desktop.extension.ExtensionCompatibilityTest",
            "mihon.desktop.parity.DesktopProductCapabilityContractTest",
            "mihon.desktop.ui.settings.DesktopSettingsSecurityAdvancedAccessibilityTest",
            "tachiyomi.data.backup.BackupCodecContractTest",
        ).forEach(::includeTestsMatching)
    }
    useJUnitPlatform {
        excludeTags("final-parity-audit", "integration", "live-network", "network-survey")
    }
}

compose.desktop {
    application {
        mainClass = "mihon.desktop.MainKt"
        jvmArgs += listOf("-Djava.net.useSystemProxies=true")
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            // The application positions its hidden splash on the launch monitor before showing it.
            jvmArgs += "-Dmihon.desktop.startupSplash=\$APPDIR/resources/startup-splash.png"
        }

        nativeDistributions {
            // macOS codesign requires APFS; the build entrypoint validates isolated output paths.
            val distributionRoot = if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) {
                providers.environmentVariable("MIHON_MACOS_DIST_ROOT").getOrElse("/tmp/mihon-dist")
            } else {
                providers.environmentVariable("MIHON_WINDOWS_DIST_ROOT").getOrElse("/tmp/mihon-dist")
            }
            outputBaseDir.set(project.file(distributionRoot))
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "Mihon Desktop"
            packageVersion = desktopNativePackageVersion
            appResourcesRootDir.set(
                when {
                    windowsReaderMinizHost -> readerMinizAppResources.get()
                    macSourceBrowserHost -> macAppResources.get()
                    else -> project.layout.projectDirectory.dir("src/main/appResources")
                },
            )

            modules(
                "java.sql",
                "java.naming",
                "java.management",
                "java.instrument",
                "java.security.jgss",
                "java.net.http",
                "jdk.zipfs",
            )

            macOS {
                bundleID = "mihon.desktop"
                infoPlist {
                    extraKeysRawXml = project.file(
                        "src/main/resources/platform/macos/tachiyomi-url-types.plist",
                    ).readText()
                }
            }

            windows {
                iconFile.set(project.file("src/main/resources/icons/mihon-desktop.ico"))
                menuGroup = "Mihon"
                upgradeUuid = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
            }
        }
    }
}
