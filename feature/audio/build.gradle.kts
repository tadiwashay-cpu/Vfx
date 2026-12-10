plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.vvfx.feature.audio"
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:ui"))
    api(libs.media3.common)
    implementation(libs.kotlinx.coroutines.android)
}
