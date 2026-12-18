// Root build file. Versions pinned to what this repo's dev machine had in
// its Gradle cache (AGP 9.1.0 / Kotlin 2.2.10 / Gradle 9.3.1); Android
// Studio may suggest bumps — accept them there, then update these pins.
plugins {
    id("com.android.application") version "9.1.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
}
