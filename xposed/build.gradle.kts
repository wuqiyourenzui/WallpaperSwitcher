plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wallpaperswitcher.desktophook"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wallpaperswitcher.desktophook"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    signingConfigs {
        create("orig") {
            storeFile = rootProject.file("tools/wps-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("orig")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("orig")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // LSPosed 在运行时提供这些类；这里只用于编译，绝不能打进 APK。
    compileOnly(files("libs/api-82.jar"))
}
