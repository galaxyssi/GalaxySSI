plugins {
    id("com.android.library")
    kotlin("android")
}

// Compile the phone's actual sources, with an explicit allowlist. No phone runtime
// project, assets, native models, or application manifest enters the watch build.
val syncPhoneSources by tasks.registering(Sync::class) {
    from("../../android/app/src/main/java") {
        include(
            "com/galaxyssi/chat/AgentEncryptedRowCache.kt",
            "com/galaxyssi/chat/RuntimeCachePolicy.kt",
            "com/galaxyssi/chat/PhoneRelationshipRouteCache.kt",
            "com/galaxyssi/chat/AgentInvocationMetadataCache.kt",
            "com/galaxyssi/chat/RetiredAgentModelPolicy.kt",
            "com/galaxyssi/chat/ContactReminderPolicy.kt",
            "com/galaxyssi/chat/AgentEncryptedStorage.kt",
            "com/galaxyssi/chat/NearbyContactProtocol.kt",
            "com/galaxyssi/chat/AndroidPersistentSignalStore.kt",
            "com/galaxyssi/chat/GalaxySSICrypto.kt",
            "com/galaxyssi/chat/PhoneRelationshipIdentityBinding.kt",
            "com/galaxyssi/chat/PhonePairingControlReceipt.kt",
            "com/galaxyssi/chat/GalaxySSIDeviceIdentity.kt",
            "com/galaxyssi/chat/GalaxySSILinkProtocol.kt",
            "com/galaxyssi/chat/GalaxySSIMqttWireChunking.kt",
            "com/galaxyssi/chat/Mqtt*.kt",
            "com/galaxyssi/chat/AndroidMqttChunks.kt",
            "com/galaxyssi/chat/GalaxySSILinkInbox.kt",
            "com/galaxyssi/chat/GalaxySSILinkTransportDiagnostics.kt"
        )
        exclude("com/galaxyssi/chat/MqttGuardedPublish.kt") // Instrumentation of the phone-only publisher.
    }
    from("../../android/app/src/main/java") {
        include("com/galaxyssi/chat/PhoneContactCard.kt")
        // Only the profile storage adapter differs; signing, validation and rendezvous remain shared.
        filter { line: String -> line.replace("AppStore.profile(context)", "WatchContactProfile.current(context)") }
    }
    into(layout.buildDirectory.dir("generated/phone-sources"))
}

val phoneRoot = file("../../android/app/src/main/java/com/galaxyssi/chat")
val sharedModelSources = layout.buildDirectory.dir("generated/watch-model")
val generateSharedModel by tasks.registering {
    inputs.files(phoneRoot.resolve("AgentModelSelectionSettings.kt"), phoneRoot.resolve("AgentNativeToolRegistry.kt"))
    outputs.dir(sharedModelSources)
    doLast {
        val dir = sharedModelSources.get().asFile.apply { mkdirs() }
        val profile = phoneRoot.resolve("AgentModelSelectionSettings.kt").readText()
        val codec = phoneRoot.resolve("AgentNativeToolRegistry.kt").readText()
        require("object AgentModelSelectionPolicy {" in profile && "object AgentNativeJsonCodec {" in codec)
        dir.resolve("AgentInvocationProfile.kt").writeText(profile.substringBefore("object AgentModelSelectionPolicy {")
            .replace("\${BuildConfig.VERSION_CODE}:\${BuildConfig.VERSION_NAME}", "watch-model-v1"))
        dir.resolve("AgentNativeJsonCodec.kt").writeText("package com.galaxyssi.chat\nimport java.security.MessageDigest\nimport java.util.Locale\n" +
            "object AgentNativeJsonCodec {" + codec.substringAfter("object AgentNativeJsonCodec {"))
    }
}
android {
    namespace = "com.galaxyssi.watch.link"
    compileSdk = 35
    defaultConfig {
        minSdk = 33
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.getByName("main").java.srcDir(syncPhoneSources.map { it.destinationDir })
    sourceSets.getByName("main").java.srcDir(sharedModelSources)
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        jniLibs.useLegacyPackaging = true
        jniLibs.excludes += "**/libsignal_jni_testing.so"
        resources.excludes += listOf("**/*.dll", "**/*.dylib", "**/*.so")
    }
}
tasks.named("preBuild").configure { dependsOn(syncPhoneSources, generateSharedModel) }
// Run the phone's transport contract tests against the sources shipped on Wear OS.
val syncPhoneTransportTests by tasks.registering(Sync::class) {
    from("../../android/app/src/test/java") {
        listOf("MqttPoolTestRig", "MqttBrokerPoolTest", "MqttPoolTransportTest", "MqttPeerRoutesTest",
            "MqttMultipathPolicyTest", "MqttDeliveryDispatchTest", "MqttRouteAdvertisementTest",
            "MqttChunkReceiptsTest", "MqttChunkFlowTest", "MqttReceiptRetryTest", "MqttTrafficPolicyTest",
            "MqttOutboxRetryWindowTest", "MqttInboxDispatchGateTest", "MqttInboundRoutePoolTest",
            "MqttInboundBindingsTest", "GalaxySSIMqttWireChunkingTest", "PhoneContactCardTest",
            "PhoneRelationshipIdentityBindingTest", "PhonePairingControlReceiptTest").forEach { include("com/galaxyssi/chat/$it.kt") }
    }
    into(layout.buildDirectory.dir("generated/phone-tests"))
}
android.sourceSets.getByName("test").java.srcDir(syncPhoneTransportTests.map { it.destinationDir })
tasks.named("preBuild").configure { dependsOn(syncPhoneTransportTests) }
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    api("org.signal:libsignal-android:0.109.1")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

val syncRouteDeviceTests by tasks.registering(Sync::class) {
    from("../../android/app/src/androidTest/java") {
        include("com/galaxyssi/chat/MqttRouteStateDeviceTest.kt")
    }
    into(layout.buildDirectory.dir("generated/route-device-tests"))
}
android.sourceSets.getByName("androidTest").java.srcDir(syncRouteDeviceTests.map { it.destinationDir })
tasks.named("preBuild").configure { dependsOn(syncRouteDeviceTests) }
