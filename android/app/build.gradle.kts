plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.supernova.mobile"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.supernova.mobile"
        minSdk = 26
        // Keep targetSdk at 36 for now. compileSdk and targetSdk serve
        // different purposes; compiling against API 37 does not opt into
        // Android 17 runtime behavior by itself.
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
    }

    sourceSets["main"].jniLibs.srcDir("src/main/jniLibs")

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.12.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-extended")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
