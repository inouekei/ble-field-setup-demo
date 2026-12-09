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

rootProject.name = "ble-field-setup-demo"

// Pure Kotlin protocol / domain logic. Builds and tests on any JVM, no Android SDK needed.
include(":core")
// Android app (Jetpack Compose).
include(":app")
