plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.vvfx.feature.timeline"
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:ui"))
    implementation(libs.kotlinx.coroutines.android)
}
