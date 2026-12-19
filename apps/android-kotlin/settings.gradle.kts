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
        // Mozilla GeckoView (pinned in app/build.gradle.kts).
        maven { url = uri("https://maven.mozilla.org/maven2/") }
    }
}
rootProject.name = "VisionXR"
include(":app")
