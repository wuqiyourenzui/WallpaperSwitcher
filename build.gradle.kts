plugins {
    id("com.android.application") version "8.2.2" apply false
    // Kotlin 2.x：Miuix（Compose Multiplatform 库）用 Kotlin 2 的元数据编译，1.9 读不了。
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    // Kotlin 2 起 Compose 编译器随 Kotlin 一起发布，由这个插件启用（不再有
    // kotlinCompilerExtensionVersion 那一套）。
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("com.google.devtools.ksp") version "2.0.21-1.0.28" apply false
}
