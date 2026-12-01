import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The release key lives outside the repository. Without it, debug builds use the SDK's debug key
// and release builds come out unsigned - enough for anyone building from source. With it, debug
// builds are signed with the release key as well, so a debug APK (which can be read with run-as)
// installs over a released one and back without losing settings.
val releaseKeyFile = file(
    System.getenv("BOXTORDP_KEYSTORE_PROPERTIES")
        ?: "${System.getProperty("user.home")}/.config/boxtordp-release/keystore.properties"
)
val releaseKey = Properties().apply { if (releaseKeyFile.exists()) releaseKeyFile.inputStream().use { load(it) } }

android {
    namespace = "tr.inversa.boxtordp"
    compileSdk = 36

    defaultConfig {
        applicationId = "tr.inversa.boxtordp"
        minSdk = 26
        targetSdk = 36
        versionCode = 100
        versionName = "1.0"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    signingConfigs {
        if (releaseKey.isNotEmpty()) {
            create("release") {
                storeFile = file(releaseKey.getProperty("storeFile"))
                storePassword = releaseKey.getProperty("storePassword")
                keyAlias = releaseKey.getProperty("keyAlias")
                keyPassword = releaseKey.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        val key = signingConfigs.findByName("release")
        getByName("release") {
            // no R8: JNI calls Kotlin methods by name
            isMinifyEnabled = false
            if (key != null) signingConfig = key
        }
        getByName("debug") {
            if (key != null) signingConfig = key
        }
    }

    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// 0.17 shipped an APK containing librdpspike.so while the code already asked for "boxtordp":
// UnsatisfiedLinkError before the first screen. The JNI libraries are built outside Gradle by
// native/build-jni.sh, so nothing noticed. Fail the build instead of shipping that again.
val jniAbis = listOf("armeabi-v7a", "arm64-v8a")
val jniLibName = "libboxtordp.so"

val checkJniLibs by tasks.registering {
    doLast {
        val missing = jniAbis.filterNot { file("src/main/jniLibs/$it/$jniLibName").exists() }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "$jniLibName missing for ${missing.joinToString(", ")}. " +
                    "Run: ${missing.joinToString("; ") { "native/build-jni.sh $it" }}"
            )
        }
    }
}

tasks.named("preBuild") { dependsOn(checkJniLibs) }
