import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}

fun rawLocalConfig(key: String): String =
    (localProps.getProperty(key) ?: System.getenv(key).orEmpty()).trim()
        .replace("\r", "").replace("\n", "")

fun localConfig(key: String): String =
    rawLocalConfig(key).replace("\\", "\\\\").replace("\"", "\\\"")

val releaseStoreFile = rawLocalConfig("RELEASE_STORE_FILE")
val releaseStorePassword = rawLocalConfig("RELEASE_STORE_PASSWORD")
val releaseKeyAlias = rawLocalConfig("RELEASE_KEY_ALIAS")
val releaseKeyPassword = rawLocalConfig("RELEASE_KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFile.isNotEmpty() &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "dev.realassistant"
    compileSdk = 36

    defaultConfig {
        applicationId = "club.funnyhat.realassistant"
        minSdk = 33
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GOOGLE_OAUTH_CLIENT_ID", "\"${localConfig("GOOGLE_OAUTH_CLIENT_ID")}\"")
        buildConfigField("String", "GOOGLE_OAUTH_CLIENT_SECRET", "\"${localConfig("GOOGLE_OAUTH_CLIENT_SECRET")}\"")
        buildConfigField("String", "GOOGLE_OAUTH_PROJECT_ID", "\"${localConfig("GOOGLE_OAUTH_PROJECT_ID")}\"")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // Keep VCS metadata out of release APKs for F-Droid reproducible builds.
            vcsInfo {
                include = false
            }
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.activity:activity-compose:1.12.2")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-text")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.window:window:1.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("org.json:json:20250517")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
