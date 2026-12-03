pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
        // 兜底：上面四个国内镜像都缺某个插件时（真机上踩过：KSP 2.0.21-1.0.28
        // 刚发布时国内镜像还没同步，GitHub Actions 直接 "plugin was not found"）
        // 继续往下找。顺序keep 国内在前，这两个只在镜像失手时才被访问。
        maven { url = uri("https://repo.maven.apache.org/maven2") }
        gradlePluginPortal()
        maven { url = uri("https://maven.google.com") }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
        maven { url = uri("https://repo.maven.apache.org/maven2") }
    }
}

rootProject.name = "WallpaperSwitcher"
include(":app")
include(":xposed")
