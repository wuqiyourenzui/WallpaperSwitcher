plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.wallpaperswitcher"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wallpaperswitcher"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.3"
        // 帧耗时诊断（FrameJank）：release 默认关闭；要测帧时用
        //   sh build.sh assembleRelease -PframeJank=true
        // 之前它绑的是 BuildConfig.DEBUG，而 BuildConfig.DEBUG 就是 debuggable 标志，
        // 为让它可用而把整个包设成 debuggable 的代价太大（ART 不做 AOT）。
        buildConfigField(
            "boolean",
            "FRAME_JANK",
            (project.findProperty("frameJank") as? String ?: "false"),
        )
    }

    // 原签名密钥不在版本库里（.gitignore 排掉：公开后任何人都能给同名包签更新）。
    // 有 keystore 的机器（本机）才建 orig 签名配置 —— 真机覆盖安装不会丢数据；
    // 没有 keystore 的环境（GitHub Actions 的干净 checkout）退回 AGP 自带的
    // debug 签名，照样能出 APK，只是不能覆盖安装到已有原签名的设备上。
    val origKeystore = rootProject.file("tools/wps-debug.keystore")
    signingConfigs {
        if (origKeystore.exists()) {
            create("orig") {
                storeFile = origKeystore
                // 这是 Android 标准 debug 密钥（密码固定 "android"），仅用于本地覆盖安装；
                // 正式上架请换成自己的 release keystore。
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
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed with the same (original) debug key so the optimized build
            // installs **over** the debug build on the tablet and keeps updating
            // in place (no uninstall, no data loss). Swap in a real release
            // keystore before handing this APK to anyone else.
            // 没有原 keystore 时（CI）不设签名配置 —— 用 AGP 默认 debug 签名。
            signingConfigs.findByName("orig")?.let { signingConfig = it }
            // 必须是 false。debuggable 的包 ART 只做 verify、不做 AOT（实测 base.odex 只有
            // 148 KB，主线程 84% 的 CPU 采样落在 libart 解释器里）—— 每一帧 Compose 都在
            // 解释执行，冷启动 750ms、首帧 400ms 级长帧主要就是这个原因。
            // 代价：不能再 adb run-as 读私有目录；日志已写外部私有目录
            // (Android/data/<pkg>/files/framestats.log)，数据库用 root 读即可。
            isDebuggable = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // BuildConfig.DEBUG 用来把 FrameJank（帧耗时诊断）限制在 debug 构建里；
        // AGP 8 默认关闭这个特性。
        buildConfig = true
    }


    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // Compose 1.7 带进来一个原生库（libandroidx.graphics.path.so）。AGP 8.2 只做
        // 4KB 对齐，而 Android 15+ 会检查"未压缩 .so 是否 16KB 对齐"，不满足就弹
        // "应用兼容性"警告。改成传统压缩打包：压缩后的库不参与这项检查
        //（代价只是首次启动解压几百 KB）。
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        // The whole project is checked in CI (`gradle lintDebug`); the findings
        // that exist TODAY are frozen in lint-baseline.xml so the task passes and
        // only NEW problems fail the build. Delete entries from the baseline as
        // they are fixed - never regenerate it wholesale.
        baseline = file("lint-baseline.xml")
        // A lint failure must fail the build (otherwise the baseline is pointless).
        abortOnError = true
        // Warnings are reported but do not fail: the baseline covers them anyway,
        // and a warning-only failure would make unrelated PRs red.
        warningsAsErrors = false
        checkDependencies = false
        htmlReport = true
        xmlReport = true
        textReport = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // 瀑布流排版（阅读 `articleStyle == 3`）用 LazyVerticalStaggeredGrid，它在
    // foundation 里；BOM 已管理版本，所以不写版本号。
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    // Pin the animation core version: M3 1.2.x progress indicators call
    // KeyframesSpecConfig.at(...), which only exists in animation-core 1.6.0.
    // A transitive dependency resolving to an older version crashed with
    // NoSuchMethodError as soon as any CircularProgressIndicator was shown.
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.navigation:navigation-compose:2.7.6")

    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    implementation("androidx.work:work-runtime-ktx:2.9.0")

    implementation("io.coil-kt:coil-compose:2.5.0")
    // Media3/ExoPlayer: 阅读-style video playback (mp4 + HLS + custom headers).
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    // WebDAV PROPFIND: the platform HttpURLConnection rejects the method on
    // Android. Already on the classpath transitively through Coil; pinned here
    // because the online sources use it directly.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Miuix：MIUI/HyperOS 风格的 Compose Multiplatform 组件库。
    // 0.2.9 是最后一个依赖 Compose 1.7 的版本（compileSdk 34 就够，工具链不用大动）；
    // 0.3+ 起要 Compose 1.8 / compileSdk 35。
    implementation("top.yukonga.miuix.kmp:miuix-android:0.2.9")
    // 阅读 (Legado) 订阅源规则引擎: CSS 选择器 / JSONPath / XPath.
    // The rule syntax itself is implemented in this project (engine/legado);
    // these are the underlying parsers the format relies on.
    implementation("org.jsoup:jsoup:1.16.2")
    implementation("com.jayway.jsonpath:json-path:2.10.0")
    implementation("cn.wanghaomiao:JsoupXpath:2.5.3")
    // 阅读 JS 规则 (@js: / <js>): Rhino, the engine Legado itself builds on.
    implementation("org.mozilla:rhino:1.8.1")
    implementation("io.coil-kt:coil-video:2.5.0")  // 视频帧缩略图

    // SMB/CIFS 网上邻居（SMB2/3）：浏览目录 + 流式下载 + 随机读（视频拖动 / zip）。
    //
    // 2026-12-09 从 jcifs-ng 换成 smbj：Windows 主机 //192.168.1.10 只接受空密码的
    // guest 会话，jcifs-ng 在空密码时会退化成匿名，服务端一律 STATUS_ACCESS_DENIED。
    //
    // 2026-12-09 晚修正（上一次装机版的 SMB 是坏的，点了直接报
    //   NoClassDefFoundError: net/engio/mbassy/bus/SyncMessageBus）：
    // 旧做法是把 smbj jar 里的 @Handler 注解和事件总线调用用字节码改写摘掉，
    // 结果两个问题——① 改写留下压栈后未消费的 new 指令，JVM 校验直接
    //   VerifyError: Operand stack overflow（Connection.init）；② SyncMessageBus
    //   仍被 new 出来但依赖缺失。
    // 现在改成完全不改 smbj 字节码：用上游原版 jar，事件总线的几个类由本项目
    // 在 app/src/main/java/net/engio/mbassy/ 下提供空实现（无反射、无 mbassador）。
    // 另外 NTLM 认证需要 com.hierynomus:asn-one，之前漏了，guest 登录必崩，一并补上。
    implementation(files("../tools/smbj/smbj-0.13.0.jar"))
    implementation("com.hierynomus:asn-one:0.6.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")

    implementation("androidx.documentfile:documentfile:1.0.1")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test-junit"))
}

