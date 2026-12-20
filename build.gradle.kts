// Top-level build file. AGP 9.4 provides built-in Kotlin: the kotlin-android
// plugin is NOT applied anywhere. Declaring the compose and serialization
// Kotlin plugins at 2.3.21 aligns the built-in KGP to Kotlin 2.3.21.
plugins {
    id("com.android.application") version "9.4.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.21" apply false
}
