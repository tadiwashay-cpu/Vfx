plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.vvfx.feature.preview"
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:ui"))
    implementation(project(":feature:effects"))
    implementation(project(":feature:audio"))
    api(libs.media3.exoplayer)
    implementation(libs.media3.effect)
    implementation(libs.kotlinx.coroutines.android)
}
