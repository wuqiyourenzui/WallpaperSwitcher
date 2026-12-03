// 仓库按环境分两套：
//   - 本机（国内网络）：阿里云/华为云镜像优先，官方源兜底；
//   - GitHub Actions：直接用官方源。实测 GitHub runner 访问
//     maven.aliyun.com/repository/{gradle-plugin,google} 返回 **502**，
//     Gradle 拿到 5xx 就整轮解析失败（报 "plugin ... was not found"），
//     根本轮不到后面的兜底源 —— 所以 CI 侧不能再把国内镜像排在前面。
pluginManagement {
    repositories {
        if (System.getenv("CI") == "true") { // GitHub runner 走官方源
            google()
            mavenCentral()
            gradlePluginPortal()
        } else {
            maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/public") }
            maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
            maven { url = uri("https://repo.maven.apache.org/maven2") }
            gradlePluginPortal()
            maven { url = uri("https://maven.google.com") }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (System.getenv("CI") == "true") { // GitHub runner 走官方源
            google()
            mavenCentral()
        } else {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/public") }
            maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
            maven { url = uri("https://repo.maven.apache.org/maven2") }
        }
    }
}

rootProject.name = "WallpaperSwitcher"
include(":app")
include(":xposed")
