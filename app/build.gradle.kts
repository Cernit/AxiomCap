plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val nativeDir = layout.buildDirectory.dir("generated/engine")
val tunAssets = layout.buildDirectory.dir("generated/tunAssets")
val sdk = androidComponents.sdkComponents.sdkDirectory
val abis = providers.gradleProperty("axiom.abis").orElse("arm64-v8a,x86_64")
val buildEngine =
    tasks.register<Exec>("buildEngine") {
        workingDir(rootProject.file("engine"))
        inputs.files(
            fileTree(workingDir) {
                include("*.go", "*.js", "*.c", "root/tun.c", "*.h", "go.*", "build.sh")
                exclude("*_test.go")
            }
        )
        inputs.property("abis", abis)
        outputs.dir(nativeDir)
        outputs.dir(tunAssets)
        commandLine("bash", "build.sh", sdk.get().asFile, nativeDir.get().asFile, abis.get(), tunAssets.get().asFile)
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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    sourceSets["main"].assets.directories.add(tunAssets.get().asFile.path)
    sourceSets["main"].jniLibs.directories.add(nativeDir.get().asFile.path)
}

tasks.named("preBuild") { dependsOn(buildEngine) }

dependencies {
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.ui:ui:1.10.4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.10.4")
}
