import java.security.MessageDigest
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    kotlin("android")
}

val runtimeJniRoot = rootProject.file("../../build/runtime/android-jni-libs")
val runtimeAssetRoot = providers.gradleProperty("galaxyssi.runtimeAssetRoot")
    .map(rootProject::file)
    .orElse(rootProject.file("../../build/runtime/android-assets"))
    .get()
val qnnCompatJniRoot = layout.buildDirectory.dir("generated/qnn-compat-jni")
val nativeMemoryJniRoot = layout.buildDirectory.dir("generated/memory-native/jni")
val androidNdkVersion = "29.0.13113456"
val androidNdkHostTag = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> "windows-x86_64"
    System.getProperty("os.name").startsWith("Mac", ignoreCase = true) -> "darwin-x86_64"
    else -> "linux-x86_64"
}
val requireEmbeddedRuntime = providers.gradleProperty("galaxyssi.requireEmbeddedRuntime")
    .map(String::toBoolean)
    .orElse(true)
val realtimeAsrCredentialBrokerUrl = providers.gradleProperty("galaxyssi.realtimeAsrCredentialBrokerUrl")
    .orElse("")
val bundledWhisperAsset = file("src/main/assets/ggml-tiny.bin")
val bundledWhisperAssets = fileTree("src/main/assets") {
    include("ggml-*.bin")
}
val whisperNativeSourceRoot = file("src/main/cpp")
val whisperNativeBuildFingerprint = MessageDigest.getInstance("SHA-256").let { digest ->
    listOf(
        "CMakeLists.txt",
        "WHISPER_CPP_VERSION.md",
        "whisper_jni_v2.cpp",
        "whispercpp/src/whisper.cpp",
        "whispercpp/ggml/src/ggml.c"
    ).map(whisperNativeSourceRoot::resolve).forEach { source ->
        check(source.isFile) { "Whisper native fingerprint source is missing: $source" }
        digest.update(source.relativeTo(whisperNativeSourceRoot).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
        source.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
    }
    digest.digest().joinToString("") { byte: Byte -> "%02x".format(byte) }
}
val bundledWhisperVerification = tasks.register("verifyBundledWhisperModel") {
    inputs.files(bundledWhisperAssets)
    val receipt = layout.buildDirectory.file("verification/whisper-tiny.sha256")
    outputs.file(receipt)
    doLast {
        val expectedSize = 77_691_713L
        val expectedSha256 = "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21"
        check(bundledWhisperAsset.isFile) { "Bundled Whisper Tiny model is missing" }
        check(bundledWhisperAsset.length() == expectedSize) {
            "Bundled Whisper Tiny size does not match the pinned catalog"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        bundledWhisperAsset.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { byte: Byte -> "%02x".format(byte) }
        check(actual == expectedSha256) { "Bundled Whisper Tiny SHA-256 does not match the pinned catalog" }
        val unexpected = file("src/main/assets").listFiles().orEmpty()
            .filter { it.name.startsWith("ggml-") && it.name.endsWith(".bin") && it.name != bundledWhisperAsset.name }
        check(unexpected.isEmpty()) {
            "Only Whisper Tiny may be bundled; found ${unexpected.joinToString { it.name }}"
        }
        receipt.get().asFile.apply {
            parentFile.mkdirs()
            writeText(actual)
        }
    }
}

val whisperCpuBackendIsolationVerification = tasks.register("verifyWhisperCpuBackendIsolation") {
    val nativeEntryPoint = file("src/main/cpp/whisper_jni_v2.cpp")
    val nativeBuild = file("src/main/cpp/CMakeLists.txt")
    inputs.files(nativeEntryPoint, nativeBuild)
    doLast {
        val source = nativeEntryPoint.readText()
        check("ggml_backend_load_all" !in source && "dladdr(" !in source) {
            "The CPU Whisper runtime must not scan APK native libraries; device-specific backends use dedicated runtimes"
        }
        check(Regex("foreach\\(GGML_TARGET\\s+ggml\\s+ggml-base\\s+ggml-cpu\\)").containsMatchIn(nativeBuild.readText())) {
            "The Android CPU Whisper tensor kernels must retain release-grade compiler optimization"
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(bundledWhisperVerification, whisperCpuBackendIsolationVerification)
}

val stageCurrentNdkSharedRuntime = tasks.register<Copy>("stageCurrentNdkSharedRuntime") {
    val ndkSharedRuntime = file(
        "${android.sdkDirectory}/ndk/$androidNdkVersion/toolchains/llvm/prebuilt/$androidNdkHostTag/" +
            "sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"
    )
    from(ndkSharedRuntime)
    into(qnnCompatJniRoot.map { it.dir("arm64-v8a") })
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(stageCurrentNdkSharedRuntime)
}

val buildNativeMemory = tasks.register<Exec>("buildNativeMemory") {
    val source = rootProject.file("memory-native")
    inputs.files(fileTree(source) { exclude("target/**") })
    inputs.file(rootProject.file("../../tools/dev/build-memory-native.mjs"))
    outputs.file(nativeMemoryJniRoot.map { it.file("arm64-v8a/libgalaxyssi_memory_native.so") })
    commandLine(listOf("node", rootProject.file("../../tools/dev/build-memory-native.mjs").absolutePath,
        "--sdk", android.sdkDirectory.absolutePath, "--output", nativeMemoryJniRoot.get().asFile.absolutePath) +
        if (gradle.startParameter.isOffline) listOf("--offline") else emptyList())
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(buildNativeMemory) }

val stageInteractiveBrowserHelpers = tasks.register<Sync>("stageInteractiveBrowserHelpers") {
    from(rootProject.file("../../tools/runtime")) {
        include("browser-session-engine.cjs", "browser-session-cli.cjs", "browser-user-control.cjs", "browser-service-supervisor.cjs",
            "browser-operation-receipts.cjs", "browser-runtime-readiness.cjs")
        into("interactive-browser")
    }
    into(layout.buildDirectory.dir("generated/interactive-browser-assets"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(stageInteractiveBrowserHelpers) }

tasks.matching { task ->
    task.name.startsWith("merge") && task.name.endsWith("NativeLibs")
}.configureEach {
    doLast {
        val nativeOutputs = outputs.files.files.filter { it.exists() }
        check(nativeOutputs.isNotEmpty()) { "Android native merge produced no auditable output" }
        providers.exec {
            commandLine(
                listOf(
                    "node",
                    rootProject.file("../../tools/dev/normalize-android-native-page-size.mjs").absolutePath
                ) + nativeOutputs.map { it.absolutePath }
            )
        }.result.get().assertNormalExitValue()
    }
}

android {
    namespace = "com.galaxyssi.chat"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.galaxyssi.chat"
        minSdk = 26
        targetSdk = 34
        versionCode = 1923
        versionName = "0.20.121"
        testInstrumentationRunner = when (providers.gradleProperty("healthResearchAcceptance").orNull) {
            "true" -> "com.galaxyssi.chat.HealthResearchAcceptanceRunner"
            "related" -> "com.galaxyssi.chat.HealthRelatedResearchAcceptanceRunner"
            "revocation" -> "com.galaxyssi.chat.HealthRevocationAcceptanceRunner"
            "clarification" -> "com.galaxyssi.chat.HealthClarificationAcceptanceRunner"
            "clarification-receipts" -> "com.galaxyssi.chat.HealthClarificationReceiptAcceptanceRunner"
            else -> "androidx.test.runner.AndroidJUnitRunner"
        }
        buildConfigField("String", "WHISPER_NATIVE_VERSION", "\"v1.9.1-f049fff95a08\"")
        buildConfigField("String", "WHISPER_NATIVE_BUILD_FINGERPRINT", "\"$whisperNativeBuildFingerprint\"")
        buildConfigField("String", "QNN_RUNTIME_VERSION", "\"2.47.0\"")
        buildConfigField(
            "String",
            "REALTIME_ASR_CREDENTIAL_BROKER_URL",
            "\"${realtimeAsrCredentialBrokerUrl.get().replace("\\", "\\\\").replace("\"", "\\\"")}\""
        )

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    ndkVersion = androidNdkVersion
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        noCompress += listOf("bin", "img", "onnx", "sarpack")
    }

    sourceSets {
        getByName("test").java.srcDir("src/testFixtures/collaboration")
        getByName("androidTest").java.srcDir("src/testFixtures/collaboration")
        getByName("main") {
            jniLibs.srcDir(runtimeJniRoot)
            jniLibs.srcDir(qnnCompatJniRoot)
            jniLibs.srcDir(nativeMemoryJniRoot)
            assets.srcDir(runtimeAssetRoot)
            assets.srcDir(layout.buildDirectory.dir("generated/interactive-browser-assets"))
            assets.srcDir(rootProject.file("../desktop/core/galaxyssi-link/backend/research_contract"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "SENSITIVE_DIAGNOSTICS_ENABLED", "true")
        }
        getByName("release") {
            isDebuggable = false
            proguardFiles("health-reader-rules.pro")
            buildConfigField("boolean", "SENSITIVE_DIAGNOSTICS_ENABLED", "false")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // AGP's strip task can invalidate the 16 KB LOAD layout produced by patchelf.
            keepDebugSymbols += setOf("**/*.so")
            excludes += setOf(
                "**/libsignal_jni_testing.so"
            )
            pickFirsts += setOf(
                "**/libomp.so",
                "**/libQnnHtp.so",
                "**/libQnnHtpPrepare.so",
                "**/libQnnHtpV79Skel.so",
                "**/libQnnHtpV79Stub.so",
                "**/libQnnHtpV81Skel.so",
                "**/libQnnHtpV81Stub.so",
                "**/libQnnSystem.so"
            )
        }
        resources {
            merges += setOf("META-INF/LICENSE", "META-INF/NOTICE", "META-INF/LICENSE.txt", "META-INF/NOTICE.txt")
            // Eclipse Collections core/API carry byte-identical copies; retain each license in the APK.
            pickFirsts += setOf("LICENSE-EPL-1.0.txt", "LICENSE-EDL-1.0.txt")
            excludes += setOf(
                "**/*.dll",
                "**/*.dylib",
                "**/*testing*.dll",
                "**/*testing*.dylib"
            )
        }
    }
}

val verifyEmbeddedRuntimeBundle = tasks.register<Exec>("verifyEmbeddedRuntimeBundle") {
    group = "verification"
    description = "Verifies the QEMU engine and bundled Linux/Python runtime packs."
    commandLine(
        "node",
        rootProject.file("../../tools/runtime/verify-android-default-runtime.mjs"),
        "--asset-root", runtimeAssetRoot,
        "--jni-root", runtimeJniRoot
    )
}

tasks.matching { task ->
    task.name == "preReleaseBuild" || (requireEmbeddedRuntime.get() && task.name == "packageDebug")
}.configureEach {
    dependsOn(verifyEmbeddedRuntimeBundle)
}

// Kotlin 2.2 otherwise resolves android.jar's JSON stubs before the JVM test implementation.
val jvmJson = configurations.create("jvmJson") { isCanBeConsumed = false }
configurations.named("testImplementation") { extendsFrom(jvmJson) }
tasks.withType<KotlinCompile>().configureEach {
    if (name.endsWith("UnitTestKotlin")) {
        libraries.setFrom(jvmJson, libraries.from.toList())
    }
}

tasks.withType<Test>().configureEach {
    val blobInteropFixture = providers.environmentVariable("GALAXYSSI_BLOB_TEST_ROOT").orElse("")
    inputs.property("galaxyssi.blobInteropFixture", blobInteropFixture)
    environment("GALAXYSSI_BLOB_TEST_ROOT", blobInteropFixture.get())
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}

// Door Skill fixtures are available only to instrumentation tests, never in the application APK.
android.sourceSets.getByName("androidTest").assets.srcDir("src/testFixtures/door")

dependencies {
    constraints {
        // The PDF reader's older transitive providers must move together.
        for (module in listOf("bcprov", "bcpkix", "bcutil")) {
            implementation("org.bouncycastle:$module-jdk15to18:1.87")
        }
    }
    implementation(project(":llama-runtime"))
    implementation(project(":collaboration-core"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation(project(path = ":paho-runtime", configuration = "packagedRuntime"))
    implementation("org.signal:libsignal-android:0.109.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.6.0.202603022253-r")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation("com.univocity:univocity-parsers:2.9.1")
    implementation("org.dhatim:fastexcel-reader:0.20.2")
    implementation("org.dhatim:fastexcel:0.20.2")
    implementation("javax.xml.stream:stax-api:1.0-2")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("xyz.rementia:openwakeword:0.1.3") {
        exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
        exclude(group = "org.apache.commons", module = "commons-math3")
    }
    implementation(files("libs/onnxruntime-android-1.24.3.aar"))
    implementation(files("libs/commons-math3-3.6.1.jar"))
    implementation("com.qualcomm.qti:qnn-runtime:2.47.0")
    implementation("com.qualcomm.qti:onnxruntime-android-qnn:2.3.0")
    implementation("com.qualcomm.qti:qnn-litert-delegate:2.47.0")
    implementation("com.qualcomm.qti:geniex-android:0.3.18")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.health.connect:connect-client:1.1.0")
    // Health Connect brings Guava at runtime; WorkManager also needs ListenableFuture at compile time.
    implementation("com.google.guava:guava:33.7.2-android")
    implementation("androidx.sqlite:sqlite-bundled:2.6.2")
    implementation("com.github.jelmerk:hnswlib-core:1.2.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.vanniktech:android-image-cropper:4.7.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
    testImplementation("junit:junit:4.13.2")
    add(jvmJson.name, "org.json:json:20260719")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
