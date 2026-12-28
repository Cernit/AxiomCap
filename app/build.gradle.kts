import java.io.ByteArrayOutputStream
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
        versionCode = 1
        versionName = "0.1.0"
        // Package dependent native libraries only for ABIs that include libaxiom.
        ndk { abiFilters.addAll(abis.get().split(',')) }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].assets.directories.add(tunAssets.get().asFile.path)
    sourceSets["main"].assets.directories.add(zygiskAssets.get().asFile.path)
    // The Go and instrumented Android tests share expectations, never ship them in the app.
    sourceSets["androidTest"].assets.directories.add(rootProject.file("tools/fixtures/core").path)
    sourceSets["main"].jniLibs.directories.add(nativeDir.get().asFile.path)
}

tasks.named("preBuild") { dependsOn(buildEngine, buildZygisk) }

dependencies {
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.ui:ui:1.10.4")
    testImplementation("junit:junit:4.13.2")
    // Issue a fresh mTLS client certificate for each instrumented test.
    androidTestImplementation("org.bouncycastle:bcpkix-jdk18on:1.80.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.10.4")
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
    from(rootProject.file("tools/shop.har"))
    from(rootProject.file("tools/shop-actions.axcap"))
    from(rootProject.file("tools/netlab.axcap"))
    into(sampleAssets.map { it.dir("samples") })
}
android.sourceSets["main"].assets.directories.add(sampleAssets.get().asFile.path)
tasks.named("preBuild") { dependsOn(bundleAnalysisSample) }

// Use the resolved Android artifacts and the modules linked into libaxiom.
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
    }
    variant.sources.assets?.addGeneratedSourceDirectory(modules, WriteOpenSourceModules::assets)
}
