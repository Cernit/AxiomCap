import groovy.json.JsonOutput
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val nativeDir = layout.buildDirectory.dir("generated/engine")
val tunAssets = layout.buildDirectory.dir("generated/tunAssets")
val zygiskAssets = layout.buildDirectory.dir("generated/zygiskAssets")
val sdk = androidComponents.sdkComponents.sdkDirectory
val abis = providers.gradleProperty("axiom.abis").orElse("arm64-v8a,x86_64")
val zygisk32 = providers.gradleProperty("axiom.zygisk32").orElse("false")

data class AppVersion(val code: Int, val name: String)

fun deriveVersionFromTag(rawTag: String): AppVersion {
    val tag = rawTag.trim()
    val match = Regex("""^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:-(alpha|beta|rc)\.(0|[1-9][0-9]*))?$""")
        .matchEntire(tag)
        ?: throw GradleException("Invalid axiom.versionTag '$rawTag'; expected vX.Y.Z or vX.Y.Z-(alpha|beta|rc).N")

    val major = match.groupValues[1].toInt()
    val minor = match.groupValues[2].toInt()
    val patch = match.groupValues[3].toInt()
    val stage = match.groupValues[4]
    val pre = match.groupValues[5].takeIf { it.isNotEmpty() }?.toInt()

    if (major !in 0..209) throw GradleException("Major version out of supported range (0..209): $tag")
    if (minor !in 0..99) throw GradleException("Minor version out of supported range (0..99): $tag")
    if (patch !in 0..99) throw GradleException("Patch version out of supported range (0..99): $tag")

    val stageOffset = when (stage) {
        "" -> 999
        "alpha" -> {
            if (pre == null || pre !in 0..299) throw GradleException("Prerelease number out of supported range (0..299): $tag")
            1 + pre
        }
        "beta" -> {
            if (pre == null || pre !in 0..299) throw GradleException("Prerelease number out of supported range (0..299): $tag")
            301 + pre
        }
        "rc" -> {
            if (pre == null || pre !in 0..299) throw GradleException("Prerelease number out of supported range (0..299): $tag")
            601 + pre
        }
        else -> throw GradleException("Unsupported release stage '$stage' in tag '$rawTag'")
    }

    val code = ((major * 100 + minor) * 100 + patch) * 1000 + stageOffset
    return AppVersion(code = code, name = tag.removePrefix("v"))
}

val appVersion = providers.gradleProperty("axiom.versionTag").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let(::deriveVersionFromTag)
    ?: AppVersion(code = 1, name = "0.1.0")

fun signingSetting(envName: String, propName: String): String? =
    providers.environmentVariable(envName).orElse(providers.gradleProperty(propName)).orNull
        ?.takeIf { it.isNotBlank() }

val releaseStorePath = signingSetting("ANDROID_KEYSTORE_PATH", "axiom.signing.storeFile")
val releaseStorePassword = signingSetting("ANDROID_KEYSTORE_PASSWORD", "axiom.signing.storePassword")
val releaseKeyAlias = signingSetting("ANDROID_KEY_ALIAS", "axiom.signing.keyAlias")
val releaseKeyPassword = signingSetting("ANDROID_KEY_PASSWORD", "axiom.signing.keyPassword")
val requireReleaseSigning = providers.gradleProperty("axiom.requireReleaseSigning").orNull?.toBoolean() == true

val signingValues = mapOf(
    "ANDROID_KEYSTORE_PATH" to releaseStorePath,
    "ANDROID_KEYSTORE_PASSWORD" to releaseStorePassword,
    "ANDROID_KEY_ALIAS" to releaseKeyAlias,
    "ANDROID_KEY_PASSWORD" to releaseKeyPassword,
)
val hasAnySigningValue = signingValues.values.any { it != null }
val missingSigningValues = signingValues.filterValues { it == null }.keys

if (requireReleaseSigning && missingSigningValues.isNotEmpty()) {
    throw GradleException("Release signing is required but missing: ${missingSigningValues.joinToString(", ")}")
}
if (hasAnySigningValue && missingSigningValues.isNotEmpty()) {
    throw GradleException("Incomplete release signing configuration; missing: ${missingSigningValues.joinToString(", ")}")
}

val releaseStoreFile = releaseStorePath?.let { path ->
    val resolved = File(path).let { if (it.isAbsolute) it else rootProject.file(path) }
    if (!resolved.isFile) {
        throw GradleException("Release keystore file does not exist: ${resolved.path}")
    }
    resolved
}
val buildEngine =
    tasks.register<Exec>("buildEngine") {
        workingDir(rootProject.file("engine"))
        inputs.files(
            fileTree(workingDir) {
                include("**/*.go", "remote_web/**", "**/*.js", "*.c", "root/tun.c", "*.h", "go.*", "build.sh")
                exclude("**/*_test.go")
            }
        )
        inputs.files(fileTree(rootProject.file("remote")) {
            include("*.go", "go.mod")
            exclude("*_test.go")
        })
        inputs.property("abis", abis)
        outputs.dir(nativeDir)
        outputs.dir(tunAssets)
        commandLine("bash", "build.sh", sdk.get().asFile, nativeDir.get().asFile, abis.get(), tunAssets.get().asFile)
    }

val buildZygisk =
    tasks.register<Exec>("buildZygisk") {
        workingDir(rootProject.file("zygisk"))
        inputs.files(
            fileTree(workingDir) {
                include("CMakeLists.txt", "build.sh", "zygisk.map.txt", "include/**", "src/**", "java-helper/**", "third_party/**")
                exclude("build/**")
            }
        )
        inputs.property("abis", abis)
        inputs.property("zygisk32", zygisk32)
        outputs.dir(zygiskAssets)
        commandLine("bash", "build.sh", sdk.get().asFile, zygiskAssets.get().asFile, abis.get(), zygisk32.get())
    }

android {
    namespace = "dev.axiomcap"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.axiomcap"
        minSdk = 29
        targetSdk = 37
        versionCode = appVersion.code
        versionName = appVersion.name
        // Package dependent native libraries only for ABIs that include libaxiom.
        ndk { abiFilters.addAll(abis.get().split(',')) }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        getByName("release") {
            if (releaseStoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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
    // Both languages must be available for offline switching, including in split APKs.
    bundle.language.enableSplit = false
    androidResources.generateLocaleConfig = true
    androidResources.localeFilters.addAll(listOf("en", "zh"))
    androidResources.noCompress.add("zip")
    sourceSets["main"].assets.directories.add(tunAssets.get().asFile.path)
    sourceSets["main"].assets.directories.add(zygiskAssets.get().asFile.path)
    // The Go and instrumented Android tests share expectations, never ship them in the app.
    sourceSets["androidTest"].assets.directories.add(rootProject.file("tools/fixtures/core").path)
    sourceSets["main"].jniLibs.directories.add(nativeDir.get().asFile.path)
}

tasks.named("preBuild") { dependsOn(buildEngine, buildZygisk) }

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.11.2")
    implementation("io.github.suqi8.coui.kmp:coui-ui:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-preference:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-icons:2.3.0")
    testImplementation("junit:junit:4.13.2")
    // Issue a fresh mTLS client certificate for each instrumented test.
    androidTestImplementation("org.bouncycastle:bcpkix-jdk18on:1.80.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.11.2")
}

// Only plugins/ ships with the app. Package optional examples separately for import tests.
fun pluginPackages(source: String, taskPrefix: String) = rootProject.file(source).listFiles().orEmpty()
    .filter { it.isDirectory }.map { dir ->
    tasks.register<Zip>(taskPrefix + dir.name.replace("-", "")) {
        from(dir)
        archiveFileName.set(dir.name + ".axplugin")
        destinationDirectory.set(layout.buildDirectory.dir("bundledPlugins/$source/" + dir.name))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
val pluginAssets = layout.buildDirectory.dir("generated/pluginAssets")
val bundledPlugins = pluginPackages("plugins", "bundlePlugin")
val pluginCatalog = tasks.register<Sync>("pluginCatalog") {
    from(bundledPlugins)
    into(pluginAssets.map { it.dir("plugins") })
}
android.sourceSets["main"].assets.directories.add(pluginAssets.get().asFile.path)
tasks.named("preBuild") { dependsOn(pluginCatalog) }

val exampleAssets = layout.buildDirectory.dir("generated/exampleAssets")
val examplePlugins = pluginPackages("examples/plugins", "bundleExamplePlugin")
val examplePluginCatalog = tasks.register<Sync>("examplePluginCatalog") {
    from(examplePlugins)
    into(exampleAssets.map { it.dir("examples") })
}
android.sourceSets["androidTest"].assets.directories.add(exampleAssets.get().asFile.path)
tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("AndroidTestAssets") ||
        it.name.startsWith("generate") && it.name.endsWith("AndroidTestLintModel") ||
        it.name.startsWith("lintAnalyze") && it.name.endsWith("AndroidTest")
}.configureEach {
    dependsOn(examplePluginCatalog)
}

// Use the same offline exchanges in the app, the walkthrough and engine tests.
val sampleAssets = layout.buildDirectory.dir("generated/sampleAssets")
val bundleAnalysisSample = tasks.register<Sync>("bundleAnalysisSample") {
    from(rootProject.file("tools/fixtures/sessions")) {
        include("shop.har", "shop-actions.axcap", "netlab.axcap")
    }
    into(sampleAssets.map { it.dir("samples") })
}
android.sourceSets["main"].assets.directories.add(sampleAssets.get().asFile.path)
tasks.named("preBuild") { dependsOn(bundleAnalysisSample) }

// Desktop targets are independent of the phone ABIs. Keep one copy of each
// archive in assets, even when the APK contains multiple libaxiom builds.
val desktopSource = rootProject.file("tools/axiomcap-mcp")
val desktopSkills = fileTree(desktopSource) {
    include("skills/axiomcap/SKILL.md", "skills/axiomcap/references/*.md")
}
val desktopNotices = fileTree("src/main/assets/notices") {
    include("Go.txt", "golang-x-sync.txt", "golang-x-net@*.txt", "golang-x-sys@*.txt",
        "golang-x-time@*.txt", "golang-x-oauth2@*.txt")
    include("flock@*.txt", "jsonschema-go@*.txt", "zeroconf@*.txt", "dns@*.txt", "mcp-go-sdk@*.txt",
        "asm@*.txt", "encoding@*.txt", "uritemplate@*.txt")
}
val desktopVersion = desktopSource.resolve("VERSION").readText().trim()
val desktopPrograms = listOf(
    "darwin-arm64", "darwin-amd64", "windows-amd64", "linux-amd64", "linux-arm64",
).associateWith { target ->
    val (os, arch) = target.split("-")
    val name = if (os == "windows") "axiomcap-mcp.exe" else "axiomcap-mcp"
    val program = layout.buildDirectory.file("desktop/$target/$name")
    tasks.register<Exec>("buildDesktop-$target") {
        workingDir(desktopSource)
        inputs.files(fileTree(desktopSource) {
            include("**/*.go", "go.mod", "go.sum", "VERSION")
            exclude("**/*_test.go")
        }, fileTree(rootProject.file("remote")) {
            include("*.go", "go.mod")
            exclude("*_test.go")
        })
        outputs.file(program)
        environment("GOOS", os)
        environment("GOARCH", arch)
        // Keep Linux binaries static for hosts without glibc, including ARM64 phones.
        environment("CGO_ENABLED", "0")
        commandLine("go", "build", "-mod=readonly", "-trimpath", "-buildvcs=false", "-ldflags=-s -w -X main.releaseStamp=AxiomCapMCP/$desktopVersion!",
            "-o", program.get().asFile, ".")
    }
}
val desktopArchives = desktopPrograms.map { (target, build) ->
    tasks.register<Zip>("zipDesktop-$target") {
        from(build) { filePermissions { unix("755") } }
        from(desktopSkills)
        from(rootProject.file("LICENSE"))
        from(desktopNotices) { into("notices") }
        archiveFileName.set("axiomcap-mcp-$target.zip")
        destinationDirectory.set(layout.buildDirectory.dir("desktopArchives/$target"))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
val desktopAssets = layout.buildDirectory.dir("generated/desktopAssets")
val bundleDesktop = tasks.register<Sync>("bundleDesktop") {
    val version = desktopSource.resolve("VERSION")
    val programs = desktopPrograms.mapValues { it.value.get().outputs.files.singleFile }
    inputs.file(version)
    from(desktopArchives) { into("downloads") }
    from(desktopSource.resolve("index.md"))
    from(desktopSkills)
    into(desktopAssets.map { it.dir("ai") })
    doLast {
        fun File.sha256() = MessageDigest.getInstance("SHA-256").digest(readBytes()).joinToString("") { "%02x".format(it) }
        fun entry(file: File) = mapOf("path" to "/" + file.relativeTo(destinationDir).invariantSeparatorsPath,
            "size" to file.length(), "sha256" to file.sha256())
        val packages = programs.mapValues { (target, program) ->
            entry(destinationDir.resolve("downloads/axiomcap-mcp-$target.zip")) +
                mapOf("executable" to program.name, "executableSha256" to program.sha256())
        }
        val skills = destinationDir.resolve("skills").walk().filter { it.isFile }.sortedBy { it.path }.map(::entry).toList()
        check(destinationDir.resolve("index.md").isFile && destinationDir.resolve("skills/axiomcap/SKILL.md").isFile)
        val manifest = mapOf("version" to desktopVersion, "packages" to packages, "skills" to skills)
        destinationDir.resolve("manifest.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
    }
}
android.sourceSets["main"].assets.directories.add(desktopAssets.get().asFile.path)
tasks.named("preBuild") { dependsOn(bundleDesktop) }

// Use the resolved Android artifacts and the modules linked into libaxiom and the desktop programs.
// Keep build paths, compiler flags and test-only dependencies out of the APK.
abstract class WriteOpenSourceModules : DefaultTask() {
    @get:Input abstract val libraries: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val engines: ConfigurableFileCollection
    @get:OutputDirectory abstract val assets: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun write() {
        val info = ByteArrayOutputStream()
        exec.exec {
            commandLine("go", "version", "-m")
            args(engines.files)
            standardOutput = info
        }
        val lines = info.toString(Charsets.UTF_8).lines()
        val modules = libraries.get().toSortedSet()
        modules.add("Go:" + lines.first().substringAfterLast(": ").removePrefix("go"))
        for (line in lines.filter { it.startsWith("\tdep\t") }) {
            val (_, _, path, version) = line.split('\t')
            if (!path.startsWith("dev.axiomcap/")) modules.add("$path:$version")
        }
        assets.file("open-source-modules.txt").get().asFile.writeText(modules.joinToString("\n"))
    }
}

androidComponents.onVariants { variant ->
    val artifacts = variant.runtimeConfiguration.incoming.artifacts.resolvedArtifacts
    val modules = tasks.register<WriteOpenSourceModules>(variant.computeTaskName("write", "OpenSourceModules")) {
        libraries.set(artifacts.map { entries ->
            entries.map { it.id.componentIdentifier }.filterIsInstance<ModuleComponentIdentifier>()
                .map { "${it.group}:${it.module}:${it.version}" }.distinct().sorted()
        })
        dependsOn(buildEngine)
        engines.from(nativeDir.map { it.asFileTree.matching { include("*/libaxiom.so") } })
        engines.from(desktopPrograms.values)
    }
    variant.sources.assets?.addGeneratedSourceDirectory(modules, WriteOpenSourceModules::assets)
}
