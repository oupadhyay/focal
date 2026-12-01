plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "app.focal.ai"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // The on-device summarizer has zero network access: page text never leaves device RAM.
    // The opt-in cloud assistant (app.focal.ai.cloud) uses only HttpsURLConnection plus
    // kotlinx-serialization's JsonElement builders, and only runs after the user connects a
    // free Gemini / OpenRouter key and explicitly summarizes or asks about a page.
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.collections.immutable)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
