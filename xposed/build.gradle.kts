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

    // 与 app 模块一致：原签名密钥不在版本库里，只有本机（有 keystore）才建 orig，
    // CI 的干净 checkout 退回 AGP 默认 debug 签名。
    val origKeystore = rootProject.file("tools/wps-debug.keystore")
    signingConfigs {
        if (origKeystore.exists()) {
            create("orig") {
                storeFile = origKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("orig")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("orig")?.let { signingConfig = it }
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
