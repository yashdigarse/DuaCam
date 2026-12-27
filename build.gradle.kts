plugins {
    // AGP 9 has Kotlin support built in, so there is no kotlin-android plugin.
    id("com.android.application") version "9.4.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
