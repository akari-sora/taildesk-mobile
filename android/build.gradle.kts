// R8 makes the release build smaller. The Android Gradle Plugin below brings version 8.7; this newer one leaves 26 KB
// more out of the code and still keeps every check for null. When the plugin is updated to one that brings R8 9.6 or
// later, this block can go.
buildscript {
    repositories { google() }
    dependencies { classpath("com.android.tools:r8:9.6.3") }
}

// The versions are written only here. Android Gradle Plugin 8.7 needs Gradle 8.9 or later and JDK 17 or later.
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}
