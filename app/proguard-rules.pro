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

# ---------------------------------------------------------------------------
# SMB 客户端换成 smbj（2026-12-09）后的 R8 规则
#
# smbj 的两个可选依赖在 Android 上不存在，但它只是"可选路径"：
#  - mbassador 的 EL 过滤（javax.el）：我们用默认的强类型订阅，不碰 EL 表达式；
#  - SPNEGO/Kerberos（org.ietf.jgss）：我们只走 NTLM，不调 GSS。
# 缺了 -dontwarn，R8 会以"Missing classes detected"直接 fail 掉 release 构建。
# ---------------------------------------------------------------------------
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**
-dontwarn net.engio.mbassy.**

# NTLM 的字节处理在 smbj 的协议包里，反射/泛型较多：整包保留，别被裁掉。
-keep class com.hierynomus.smbj.** { *; }
-keep class com.hierynomus.mssmb2.** { *; }
-keep class com.hierynomus.msdtyp.** { *; }
-keep class com.hierynomus.mserref.** { *; }
-keep class com.hierynomus.msfscc.** { *; }
-keep class com.hierynomus.protocol.** { *; }
-keep class com.hierynomus.asn1.** { *; }
-dontwarn com.hierynomus.**
# ---------------------------------------------------------------------------
# smbj 的事件总线（mbassador）已在字节码层面剥掉：见 tools/smbj/
#
# 根因（2026-12-09 release 实测）：mbassador 的 @Handler 订阅靠反射构造
# SubscriptionFactory 里的 handler invocation，R8 会把它弄坏，release 下点开
# SMB 来源抛 MessageBusException / NoClassDefFoundError(SyncMessageBus)。
# 事件总线在 Android 上没有任何用处（只用列目录/下载/随机读），所以整体去掉：
#   - 删掉 @Handler 注解
#   - SMBEventBus 的 subscribe/publish 变空实现、unsubscribe 返回 false
#   - 构造器不再 new SyncMessageBus
#   - SMBClient/Connection/Session 里的 bus.subscribe(this) 指令改 nop
# 因此这里**不需要** keep mbassador；反而要允许 R8 把它裁干净。
#
# 升级 smbj 版本时必须重跑：
#   python3 tools/smbj/patch_smbj_events.py <解包目录>
#   然后重新打 tools/smbj/smbj-<版本>-nomb.jar
# ---------------------------------------------------------------------------

