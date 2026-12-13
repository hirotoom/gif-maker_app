import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The NAS address differs per owner, so it stays out of the repository: put a line such as
// nas.url=https://pc-name.example.ts.net into local.properties.
val nasUrl: String = Properties().run {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
    getProperty("nas.url", "").trim().trimEnd('/')
}

android {
    namespace = "com.example.dougasort"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.dougasort"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        buildConfigField("String", "NAS_URL", "\"${nasUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // Keeps uploads to the NAS running (with a notification) and retries them after a lost connection.
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
