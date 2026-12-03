# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Compose
-dontwarn androidx.compose.**

# Coil needs no keep rules (its public API is used directly, no reflection).
-dontwarn coil.**

# Rhino (阅读 @js: / <js> rules): reflection + generated classes must survive R8.
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn org.mozilla.classfile.**

# 阅读 JS 里通过反射调用的辅助对象（java.getString / source.getVariable /
# cookie.setCookie / java.post …）没有任何 Kotlin 调用点，R8 会直接删掉这些方法，
# 导致 release 包里 @js: 规则静默失效 —— 必须整类保留。
-keep class com.wallpaperswitcher.engine.legado.LegadoJsHelpers { *; }
-keep class com.wallpaperswitcher.engine.legado.LegadoCookieHelper { *; }
-keep class com.wallpaperswitcher.engine.legado.LegadoJsResponse { *; }

# SMB（jcifs-ng）。
#
# 查过 jar：SMB 这条链路上没有 `Class.forName`/`ServiceLoader` 式的动态加载
# （传输层、配置类都是直接引用），所以**不需要整包 keep**；`jcifs.http.*` 引用了
# 已排除的 bcprov，只留 dontwarn，让 R8 把没用的那部分连同引用一起删掉。
-dontwarn jcifs.**
-dontwarn org.bouncycastle.**

# SMB 的 NTLM 认证要用 BouncyCastle 的 MD4（jcifs 通过**类名字符串**让 BC provider
# 反射加载 `org.bouncycastle.crypto.digests.MD4Digest`，R8 看不到这个引用）。
# 去掉这几条，连接 SMB 就会：
#   NoSuchAlgorithmException: no such algorithm: MD4 for provider BC
# 只保留 NTLM 真正用到的包（摘要/引擎/mac），别整包 keep（那样 APK 会胖 4MB）。
-keep class org.bouncycastle.crypto.digests.** { *; }
-keep class org.bouncycastle.crypto.engines.** { *; }
-keep class org.bouncycastle.crypto.macs.** { *; }
-keep class org.bouncycastle.crypto.params.** { *; }
-dontwarn org.bouncycastle.**
