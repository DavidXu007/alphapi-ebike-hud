#!/bin/bash
# 手工构建 EbikeBridge APK（不依赖 Gradle）
#
# 依赖：
#   - JDK 17（设置 JAVA_HOME）
#   - Android SDK：platforms/android-34 与 build-tools/34.0.0（设置 ANDROID_HOME）
#   - Python 3（用于往 APK 里追加 classes.dex，默认取 python3 / python）
#
# 用法：
#   export JAVA_HOME=/path/to/jdk-17
#   export ANDROID_HOME=/path/to/android-sdk
#   # 可选：自定义编译工作区（需为纯英文、无空格路径）
#   # export BUILD_DIR=/tmp/ebikebridge-build
#   bash android/build.sh
#
# 产物：android/app/build/EbikeBridge.apk
set -e

HERE="$(cd "$(dirname "$0")" && pwd)"
# Windows Git Bash 下把 /c/... 转成 C:/... 形式，供 javac 等原生程序使用
if command -v cygpath >/dev/null 2>&1; then
  HERE="$(cygpath -m "$HERE")"
fi

APP="$HERE/app"
BUILD_E="${BUILD_DIR:-$HERE/build-work}"
WORK="$BUILD_E/work"
OUT="$WORK/out"
JDK="${JAVA_HOME:?请先设置 JAVA_HOME 指向 JDK 17}"
SDK="${ANDROID_HOME:?请先设置 ANDROID_HOME 指向 Android SDK}"
PY="${PYTHON:-python3}"
command -v "$PY" >/dev/null 2>&1 || PY=python

PLATFORM="$SDK/platforms/android-34"
BUILDTOOLS="$SDK/build-tools/34.0.0"

echo "APP=$APP"
echo "JDK=$JDK"
echo "PLATFORM=$PLATFORM"
echo "WORK=$WORK"

# 0. 把源码与 manifest 复制到纯英文工作区
rm -rf "$WORK"
mkdir -p "$WORK/src" "$OUT/classes" "$OUT/gen" "$OUT/dex" "$OUT/apk"
cp -r "$APP/src/main/java/." "$WORK/src/"
cp "$APP/src/main/AndroidManifest.xml" "$WORK/AndroidManifest.xml"

# 1. aapt2 link：文本 manifest -> 合法二进制 AndroidManifest.xml，生成基础 APK + R.java
"$BUILDTOOLS/aapt2.exe" link \
    -o "$OUT/apk/base.apk" \
    -I "$PLATFORM/android.jar" \
    --manifest "$WORK/AndroidManifest.xml" \
    --java "$OUT/gen" \
    --min-sdk-version 21 \
    --target-sdk-version 34

# 2. javac 编译（在纯英文路径下用相对文件名，避开 @argfile 中文问题）
cd "$WORK/src"
find . -name "*.java" > "$OUT/sources.txt"
find "$OUT/gen" -name "R.java" >> "$OUT/sources.txt"
"$JDK/bin/javac.exe" -encoding UTF-8 -source 11 -target 11 \
    -classpath "$PLATFORM/android.jar" \
    -d "$OUT/classes" @"$OUT/sources.txt"
cd "$HERE"

# 3. d8 转 dex（直接调主类，绕开 .bat 的 JAVA_HOME 问题）
"$JDK/bin/java.exe" -cp "$BUILDTOOLS/lib/d8.jar" com.android.tools.r8.D8 \
    --lib "$PLATFORM/android.jar" \
    --min-api 21 --output "$OUT/dex" $(find "$OUT/classes" -name "*.class")

# 4. 把 classes.dex 塞进基础 APK（Python zipfile，不依赖 zip 命令）
"$PY" - "$OUT/apk/base.apk" "$OUT/dex/classes.dex" <<'PYEOF'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print('dex added')
PYEOF

# 5. zipalign 对齐
"$BUILDTOOLS/zipalign.exe" -f 4 "$OUT/apk/base.apk" "$OUT/unsigned.apk"

# 6. 生成 debug keystore（若不存在）
if [ ! -f "$BUILD_E/debug.keystore" ]; then
  "$JDK/bin/keytool.exe" -genkeypair -keyalg RSA -keysize 2048 \
    -keystore "$BUILD_E/debug.keystore" \
    -alias androiddebugkey -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" -validity 10000 >/dev/null 2>&1
  echo "keystore created"
fi

# 7. apksigner 签名（v1+v2，直接调主类）
"$JDK/bin/java.exe" -cp "$BUILDTOOLS/lib/apksigner.jar" com.android.apksigner.ApkSignerTool sign \
    --ks "$BUILD_E/debug.keystore" \
    --ks-pass pass:android --key-pass pass:android \
    --out "$OUT/EbikeBridge.apk" "$OUT/unsigned.apk"

# 8. 拷回项目目录
mkdir -p "$APP/build"
cp "$OUT/EbikeBridge.apk" "$APP/build/EbikeBridge.apk"

echo "=== APK READY ==="
ls -lh "$APP/build/EbikeBridge.apk"
"$JDK/bin/java.exe" -cp "$BUILDTOOLS/lib/apksigner.jar" com.android.apksigner.ApkSignerTool verify --print-certs "$APP/build/EbikeBridge.apk" 2>&1 | head -8
