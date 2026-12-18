plugins {
    id("com.android.application")
}

android {
    namespace = "com.atakmap.android.xv.usbspike"
    compileSdk = 36
    // Set to the NDK version installed under <sdk>/ndk/.
    ndkVersion = (findProperty("spikeNdkVersion") as String?) ?: "27.3.13750724"

    defaultConfig {
        applicationId = "com.atakmap.android.xv.usbspike"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "spike"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
