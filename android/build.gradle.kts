plugins {
    id("com.android.application") version "9.1.1" apply false
    // AGP 9.1 has built-in Kotlin support. Keep the Compose compiler plugin,
    // but do not apply org.jetbrains.kotlin.android separately.
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
}
