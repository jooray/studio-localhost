import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// Release signing: the publisher key described by ~/.apk-signing-keystore/signing.properties
// (outside the repo), overridable with STUDIO_SIGNING_PROPERTIES. Without it, release builds
// fall back to the debug key so `flutter run --release` still works.
val keystoreProperties = Properties().apply {
    val path = System.getenv("STUDIO_SIGNING_PROPERTIES")
        ?: "${System.getProperty("user.home")}/.apk-signing-keystore/signing.properties"
    val file = File(path)
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "io.github.jooray.localhoststudio"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "io.github.jooray.localhoststudio"
        minSdk = 34
        targetSdk = 36
        versionCode = flutter.versionCode
        versionName = flutter.versionName

        // arm64-v8a only; ggml picks its CPU kernels (armv8.0 .. armv9.2) at run time.
        ndk {
            abiFilters.clear()
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                abiFilters += "arm64-v8a"
                arguments += listOf("-DANDROID_STL=c++_shared", "-DCMAKE_BUILD_TYPE=Release", "-DYUE2_VULKAN=OFF")
            }
        }
    }

    // yue2.cpp (git submodule) + the JNI wrapper; the hooks patch is applied by CMake.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (keystoreProperties.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // The engine is unusably slow at -O0; build native code optimized in debug too.
            externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
        }
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    packaging {
        // Extracted to nativeLibraryDir: ggml lists that directory to find and score
        // its libggml-cpu-android_*.so variants.
        // The armv9 (SVE/SME) variants are left out: untested with this engine, and a
        // Tensor G5 then keeps the armv8.6 dotprod+i8mm+fp16 kernels that 0.5.0 used.
        jniLibs {
            useLegacyPackaging = true
            excludes += "**/libggml-cpu-android_armv9*"
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

// ACE Music's two native programs (static PIE executables named lib*.so, two CPU levels),
// built from the acemusic submodule plus patches/acemusic-android.patch. They are not part of
// the CMake build above: their llama.cpp and ggml are linked statically, apart from yue2.cpp's.
val aceJniDir = layout.buildDirectory.dir("acemusic-jni")
val buildAcemusic by tasks.registering(Exec::class) {
    description = "Builds acemusic-lm and acemusic-audio for arm64 with the NDK"
    val ndk = android.ndkDirectory
    inputs.file("../tools/build-acemusic.sh")
    inputs.file("../patches/acemusic-android.patch")
    inputs.dir("src/main/cpp/acemusic/src/cpp")
    outputs.dir(aceJniDir)
    commandLine("bash", file("../tools/build-acemusic.sh").absolutePath, ndk.absolutePath, aceJniDir.get().asFile.absolutePath)
}
android.sourceSets.getByName("main").jniLibs.srcDir(aceJniDir.get().asFile)
tasks.named("preBuild") { dependsOn(buildAcemusic) }

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    // Song playback (AudioPlayerChannel). Pure Java/Kotlin; replaces media_kit/libmpv on Android.
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    // not used directly: media3 asks for guava 33.3.1, which has CVE-2026-102554
    constraints {
        implementation("com.google.guava:guava:33.7.2-android") { because("CVE-2026-102554, fixed in 33.7.2") }
    }
    // JVM unit tests (the ACE orchestration core); android.jar's org.json is a stub there.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

flutter {
    source = "../.."
}
