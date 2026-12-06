// Standalone throwaway test app for the radio-bridge USB takeover spike.
// Not part of the XV build. Build with:
//   ..\..\gradlew -p spikes\usb-radio :app:assembleDebug
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "8.13.2"
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "usb-radio-spike"
include(":app")
