import java.util.Properties

plugins {
    id("com.android.application")
    // No separate Kotlin plugin: AGP 9's built-in Kotlin support compiles
    // the .kt sources directly.
}

android {
    namespace = "com.claudefoss.coderemote"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.claudefoss.coderemote"
        minSdk = 26
        targetSdk = 37
        versionCode = 28
        versionName = "1.0.22"
    }

    // Release signing comes from an untracked keystore.properties (see
    // keystore.properties.example) or KEYSTORE_* environment variables. Without
    // either, builds fall back to Android's default debug key, so a fresh
    // clone still builds.
    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun signingValue(key: String, env: String): String? =
        keystoreProps.getProperty(key) ?: System.getenv(env)

    val releaseSigning = signingValue("storeFile", "KEYSTORE_FILE")?.let { path ->
        signingConfigs.create("release") {
            storeFile = rootProject.file(path)
            storePassword = signingValue("storePassword", "KEYSTORE_PASSWORD")
            keyAlias = signingValue("keyAlias", "KEYSTORE_KEY_ALIAS")
            keyPassword = signingValue("keyPassword", "KEYSTORE_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            releaseSigning?.let { signingConfig = it }
        }
        debug {
            // Sign debug with the release key when available, so a debug build
            // installs as an update over a release build (same signature)
            // instead of requiring an uninstall that would lose the login.
            releaseSigning?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.activity:activity-ktx:1.12.4")
}
