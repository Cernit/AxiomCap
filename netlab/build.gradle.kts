plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val phase2TestJniLibs = layout.buildDirectory.dir("generated/phase2TestJniLibs")
val sdk = androidComponents.sdkComponents.sdkDirectory
val buildPhase2TestNative =
    tasks.register<Exec>("buildPhase2TestNative") {
        workingDir(rootProject.file("zygisk"))
        inputs.files(
            fileTree(workingDir) {
                include("CMakeLists.txt", "include/**", "src/**", "java-helper/**", "tests/android_java_hooks_jni.cpp", "third_party/**")
                exclude("build/**")
            }
        )
        outputs.dir(phase2TestJniLibs)
        commandLine("bash", "tests/build_android_test_lib.sh", sdk.get().asFile, phase2TestJniLibs.get().asFile)
    }

android {
    namespace = "dev.netlab"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.netlab"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Mount Phase 2 ART hook JNI test harness ONLY into androidTest (never production APK).
    sourceSets["androidTest"].jniLibs.directories.add(phase2TestJniLibs.get().asFile.path)
}

tasks.matching { it.name == "mergeDebugAndroidTestJniLibFolders" }.configureEach {
    dependsOn(buildPhase2TestNative)
}

tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("tools/fixtures/http/netlab-protobuf.http"))
    // Opt-in tests exercise a running service outside Gradle's inputs.
    val liveEcho = providers.environmentVariable("NETLAB_ECHO_TEST").orNull == "1"
    inputs.property("liveEcho", liveEcho)
    outputs.upToDateWhen { !liveEcho }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.protobuf:protobuf-java:3.25.5")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.10.4")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
