pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VVFX"

include(
    ":app",
    ":core:model",
    ":core:ui",
    ":core:database",
    ":feature:editor",
    ":feature:timeline",
    ":feature:preview",
    ":feature:effects",
    ":feature:audio",
    ":feature:export",
)
