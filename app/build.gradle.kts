plugins {
    alias(libs.plugins.android.application)
}

// The build number: the commit count of HEAD (a full clone is needed), or -PbuildNumber=<n>; 0 outside git.
fun git(vararg args: String): String? = try {
    providers.exec {
        commandLine("git", *args)
        workingDir = rootDir
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifEmpty { null }
} catch (e: Exception) {
    null
}
val buildNumber = providers.gradleProperty("buildNumber").orNull?.toInt()
    ?: git("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 0
// The commit it was built from, "+" when the working tree had changes.
val buildRev = (git("rev-parse", "--short", "HEAD") ?: "unknown") +
    (if (git("status", "--porcelain") != null) "+" else "")
val appVersion = "0.1.1"

// app/build/outputs/apk/<type>/xr-camera-<version>-<build>-<type>.apk
base.archivesName = "xr-camera-$appVersion-$buildNumber"

android {
    namespace = "com.nodexr.xrcam"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.nodexr.xrcam"
        // Android 12: the first release with all the MediaCodec low-latency keys and camera foreground services
        minSdk = 31
        targetSdk = 37
        versionCode = buildNumber.coerceAtLeast(1)
        versionName = appVersion
        buildConfigField("int", "BUILD_NUMBER", buildNumber.toString())
        buildConfigField("String", "BUILD_REV", "\"$buildRev\"")
    }

    signingConfigs {
        // In git, so every machine and CI sign alike and a new APK installs over an older one (no app store).
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.java.websocket)

    testImplementation(libs.junit)
    testImplementation(kotlin("test-junit"))
}
