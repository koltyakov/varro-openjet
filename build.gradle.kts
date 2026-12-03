import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import java.security.MessageDigest

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(21)
}

repositories {
    mavenCentral {
        // The IntelliJ Platform plugin resolves IDE installers from JetBrains.
        // A 429 probing Central for this synthetic module prevents that fallback.
        content { excludeModule("idea", "idea") }
    }
    intellijPlatform {
        defaultRepositories()
    }
}

/** Reads a comma-separated gradle.properties value into a list. */
fun commaSeparated(property: String): List<String> =
    providers.gradleProperty(property).orElse("").get()
        .split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)

dependencies {
    // Gson drives the whole webview protocol: Varro's transport is JSON
    // pass-through, so a mutable tree model beats generated data classes here.
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.xerial:sqlite-jdbc:3.53.4.0")
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.12.0")
    implementation("com.drewnoakes:metadata-extractor:2.19.0")
    // Remote Markdown images need a DNS-pinned HTTPS client, separate from OpenCode auth.
    implementation("com.squareup.okhttp3:okhttp-jvm:5.5.0")

    intellijPlatform {
        create(
            providers.gradleProperty("platformType"),
            providers.gradleProperty("platformVersion"),
        )
        bundledPlugins(commaSeparated("platformBundledPlugins"))
        bundledModules(commaSeparated("platformBundledModules"))
        testFramework(TestFrameworkType.Platform)
        pluginVerifier(providers.gradleProperty("pluginVerifierVersion"))
    }

    testImplementation("junit:junit:4.13.2")
}

// Resolve the release tool during ordinary CI, before a tag can start publishing.
// Access the configuration directly so resolution errors retain their real cause,
// rather than becoming the verifier task's generic "executable not found" error.
val checkPluginVerifier = tasks.register("checkPluginVerifier") {
    group = "verification"
    description = "Resolves and checksums the pinned IntelliJ Plugin Verifier."
    val verifier = configurations.named("intellijPluginVerifier")
    val expected = providers.gradleProperty("pluginVerifierSha256")
    inputs.files(verifier)
    inputs.property("sha256", expected)
    doLast {
        val checksum = expected.get()
        require(checksum.matches(Regex("[0-9a-f]{64}"))) { "pluginVerifierSha256 must be a SHA-256 checksum" }
        val executable = verifier.get().singleFile
        val actual = MessageDigest.getInstance("SHA-256").digest(executable.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actual == checksum) { "IntelliJ Plugin Verifier checksum mismatch: expected $checksum, got $actual" }
        logger.lifecycle("Verified IntelliJ Plugin Verifier ${providers.gradleProperty("pluginVerifierVersion").get()}: $actual")
    }
}
tasks.named("check") { dependsOn(checkPluginVerifier) }
tasks.named("verifyPlugin") { dependsOn(checkPluginVerifier) }

intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            val selected = providers.gradleProperty("verificationIde").orNull
            if (selected != null) {
                create("IU", selected)
            } else {
                // Cover every supported branch, including the oldest JCEF runtime.
                create("IU", "2025.2.6.3")
                create("IU", "2025.3.6.1")
                create("IU", "2026.1.5")
                create("IU", "2026.2.3")
                create("IU", "263.8311.30")
                // Gradle 2.18.1 currently fails to resolve DataGrip's DG release feed
                // through its DB product code. A local installation still verifies it.
                providers.gradleProperty("datagripVerificationPath").orNull?.let { local(it) }
            }
        }
    }
}

// A release verifies the CI-produced ZIP. Setting a plain file provider replaces
// the default buildPlugin output dependency, so no source compilation is needed.
providers.gradleProperty("verificationArchive").orNull?.let { path ->
    tasks.named<org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask>("verifyPlugin") {
        archiveFile.set(layout.projectDirectory.file(path))
    }
}

// ---------------------------------------------------------------------------
// Webview pipeline
//
// The Solid/Tailwind webview is reused verbatim from upstream Varro. `npm run
// sync` vendors `src/webview` + `src/shared` into `webview/vendor`, and
// `npm run build` emits the bundle straight into the plugin's resources so
// `processResources` picks it up like any other static asset.
// ---------------------------------------------------------------------------

val webviewDir = layout.projectDirectory.dir("webview")
val webviewOutputDir = layout.projectDirectory.dir("src/main/resources/webview")
val skipWebview = providers.gradleProperty("skipWebview").orElse("false").get().toBoolean()

fun npmCommand(vararg args: String): List<String> =
    if (System.getProperty("os.name").lowercase().contains("windows")) {
        listOf("cmd", "/c", "npm") + args
    } else {
        listOf("npm") + args
    }

val syncWebviewSources = tasks.register<Exec>("syncWebviewSources") {
    group = "varro"
    description = "Vendor the upstream Varro webview and shared sources into webview/vendor."
    workingDir = webviewDir.asFile
    commandLine(npmCommand("run", "sync"))
    onlyIf { !skipWebview }
}

val installWebviewDeps = tasks.register<Exec>("installWebviewDeps") {
    group = "varro"
    description = "Install webview npm dependencies from the committed lockfile."
    workingDir = webviewDir.asFile
    // `npm ci` installs the lockfile exactly and fails when it has drifted from
    // package.json. That strictness is the point: node and npm are pinned via
    // Volta (and matched in the Dockerfile), so any lockfile change should be a
    // deliberate dependency edit rather than a side effect of the local toolchain.
    commandLine(npmCommand("ci", "--include=optional", "--no-audit", "--no-fund"))
    inputs.files(webviewDir.file("package.json"), webviewDir.file("package-lock.json"))
    outputs.dir(webviewDir.dir("node_modules"))
    onlyIf { !skipWebview }
}

val buildWebview = tasks.register<Exec>("buildWebview") {
    group = "varro"
    description = "Build the webview bundle into src/main/resources/webview."
    dependsOn(installWebviewDeps)
    workingDir = webviewDir.asFile
    commandLine(npmCommand("run", "build"))

    inputs.dir(webviewDir.dir("src"))
    inputs.dir(webviewDir.dir("vendor"))
    inputs.dir(webviewDir.dir("scripts"))
    inputs.files(
        layout.projectDirectory.file("gradle.properties"),
        webviewDir.file("package.json"),
        // A lockfile-only bump changes the bundled dependency code without
        // touching package.json; without it the stale bundle stays UP-TO-DATE.
        webviewDir.file("package-lock.json"),
        webviewDir.file("vite.config.mts"),
        webviewDir.file("tsconfig.json"),
    )
    outputs.dir(webviewOutputDir)

    onlyIf {
        if (skipWebview) {
            logger.lifecycle("Skipping webview build (-PskipWebview=true)")
            false
        } else {
            val vendored = webviewDir.dir("vendor").asFile
            if (!vendored.isDirectory) {
                throw GradleException(
                    "webview/vendor is missing. Run `./gradlew syncWebviewSources` " +
                        "(or `cd webview && npm run sync`) to vendor the upstream Varro webview.",
                )
            }
            true
        }
    }
}

tasks.processResources {
    dependsOn(buildWebview)
    inputs.property("pluginVersion", project.version.toString())
    filesMatching("varro-build.properties") {
        expand("version" to project.version.toString())
    }
}

val testWebviewHost = tasks.register<Exec>("testWebviewHost") {
    group = "verification"
    description = "Test the JetBrains webview persistence bridge."
    dependsOn(installWebviewDeps)
    workingDir = webviewDir.asFile
    commandLine(npmCommand("run", "test:host"))
    onlyIf { !skipWebview }
}

tasks.named("check") {
    dependsOn(testWebviewHost)
}

val typecheckWebview = tasks.register<Exec>("typecheckWebview") {
    group = "verification"
    description = "Type-check the host bridge and vendored UI."
    dependsOn(installWebviewDeps)
    workingDir = webviewDir.asFile
    commandLine(npmCommand("run", "typecheck"))
    onlyIf { !skipWebview }
}

val verifyWebviewSources = tasks.register<Exec>("verifyWebviewSources") {
    group = "verification"
    description = "Verify the upstream snapshot hash without modifying vendored files."
    workingDir = webviewDir.asFile
    commandLine(npmCommand("run", "sync:check"))
    onlyIf { !skipWebview }
}

tasks.named("check") { dependsOn(typecheckWebview, verifyWebviewSources) }
buildWebview { dependsOn(verifyWebviewSources) }

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        // Inherit platform interface defaults instead of emitting compatibility
        // bridges that appear to override internal ToolWindowFactory methods.
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = "21"
    targetCompatibility = "21"
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnit()
    dependsOn(testWebviewHost)
    // Opt-in released-binary checks must not reuse a run that skipped them or tested another release.
    for (name in listOf("VARRO_OPENCODE_TEST_BINARY", "VARRO_OPENCODE_TEST_VERSION", "VARRO_OPENCODE_DESKTOP_TEST_BINARY", "VARRO_OPENCODE_V1_TEST_BINARY", "VARRO_OPENCODE_V1_TEST_VERSION")) {
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    for (name in listOf("VARRO_OPENCODE_TEST_BINARY", "VARRO_OPENCODE_DESKTOP_TEST_BINARY", "VARRO_OPENCODE_V1_TEST_BINARY")) {
        providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }?.let { inputs.file(it) }
    }
}

tasks.named<org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask>("runIde") {
    providers.gradleProperty("hostBenchmarkDirectory").orNull?.let {
        systemProperty("varro.hostBenchmark.directory", file(it).absolutePath)
    }
    providers.gradleProperty("scrollBenchmarkUrl").orNull?.let {
        systemProperty("varro.scrollBenchmark.url", it)
    }
    providers.gradleProperty("scrollBenchmarkDebugPort").orNull?.let {
        systemProperty("ide.browser.jcef.debug.port", it)
    }
    providers.gradleProperty("scrollBenchmarkFrameRate").orNull?.let {
        systemProperty("varro.scrollBenchmark.frameRate", it)
    }
}

tasks.clean {
    delete(webviewOutputDir)
}
