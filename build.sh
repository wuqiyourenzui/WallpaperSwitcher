#!/bin/sh
# 在这个文件夹里构建 WallpaperSwitcher（源码目录即工作目录）。
#
# 用法（Debian 终端里）：
#   cd /storage/emulated/0/壁纸软件/WallpaperSwitcher-src-opt
#   sh build.sh                # release 包（默认）
#   sh build.sh testDebugUnitTest   # 只跑单测
#
# 注意：/storage 是 noexec 挂载，脚本本身只能被 sh 读取执行，
# 工具链（gradle/jdk/aapt2）必须放在 /opt/wps-build（f2fs，可执行）。
set -e

SRC=/storage/emulated/0/壁纸软件/WallpaperSwitcher-src-opt
B=/opt/wps-build
SDK=$B/android-sdk
BT=$SDK/build-tools/34.0.0
CACHE=/workspace/wps-pcache          # 构建缓存放快盘，别压 FUSE

if [ ! -x "$B/gradle-8.5/bin/gradle" ]; then
    echo "工具链缺失：先运行 sh /storage/emulated/0/壁纸软件/setup-buildenv.sh" >&2
    exit 1
fi

export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64
export ANDROID_HOME=$SDK
export ANDROID_SDK_ROOT=$SDK
export GRADLE_USER_HOME=$B/gradle-home

if [ ! -f "$SRC/local.properties" ]; then
    echo "sdk.dir=$SDK" > "$SRC/local.properties"
fi

cd "$SRC"
TASKS=${*:-assembleRelease}

exec "$B/gradle-8.5/bin/gradle" --no-daemon \
    --project-cache-dir "$CACHE" \
    -Pandroid.aapt2FromMavenOverride="$BT/aapt2" \
    $TASKS
