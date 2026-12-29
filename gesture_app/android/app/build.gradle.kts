plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    namespace = "com.example.gesture_app"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "com.example.gesture_app"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = flutter.minSdkVersion
        targetSdk = flutter.targetSdkVersion
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        versionCode = flutter.versionCode
        versionName = flutter.versionName

        // Size: ship only 64-bit ARM (all modern phones, incl. the demo phone).
        // Dropping x86_64 and armeabi-v7a removes ~2/3 of the APK.
        ndk {
            abiFilters.clear()
            abiFilters += "arm64-v8a"
        }
    }

    // Keep the .tflite model uncompressed in the APK so it can be memory-mapped.
    androidResources {
        noCompress += listOf("tflite", "task")
    }

    buildTypes {
        release {
            // TODO: Add your own signing config for the release build.
            // Signing with the debug keys for now, so `flutter run --release` works.
            signingConfig = signingConfigs.getByName("debug")
            // No R8 code/resource shrinking: MediaPipe, LiteRT and WorkManager rely on
            // reflection/JNI and crash when shrunk. Costs a few MB of APK size.
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    // MediaPipe Tasks (Pose + Hand Landmarker). 0.10.x: same API as 1.x without
    // the LLM runtime 1.x pulls in, which would bloat the APK.
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
    // TFLite Interpreter (LiteRT) for gesture_int8.tflite.
    implementation("com.google.ai.edge.litert:litert:2.4.0")

    // JVM unit tests (PoseNormalizerTest checks the port against reference/ outputs).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Project rule: the APK must not exceed 200 MB. Fail the release build if it does.
val maxApkBytes = 200L * 1024 * 1024
tasks.matching { it.name == "assembleRelease" }.configureEach {
    doLast {
        val apks = layout.buildDirectory.dir("outputs/apk/release").get().asFile
            .walkTopDown().filter { it.extension == "apk" }.toList()
        apks.forEach { apk ->
            val mb = apk.length() / (1024.0 * 1024.0)
            logger.lifecycle("APK size check: ${apk.name} = ${"%.1f".format(mb)} MB (limit 200 MB)")
            if (apk.length() > maxApkBytes) {
                throw GradleException("${apk.name} is ${"%.1f".format(mb)} MB, over the 200 MB limit")
            }
        }
    }
}
