#!/bin/bash
# 手工构建 EbikeBridge APK（不依赖 Gradle）
# 注意：中文/空格路径会让 javac @argfile 解析失败，故所有编译中间产物放到纯英文路径 E:/android-build/work
set -e

BUILD_E="E:/android-build"
APP="E:/文档/SynologyDrive/AI coding/AlphaPi/骑行投屏/android/app"
WORK="$BUILD_E/work"
OUT="$WORK/out"
PY="D:/Program Files (x86)/python3/python.exe"

JDK="$BUILD_E/tools/jdk-17.0.13+11"
SDK="$BUILD_E/sdk"
PLATFORM="$SDK/platforms/android-34"
BUILDTOOLS="$SDK/build-tools/34.0.0"

echo "JDK=$JDK"
echo "PLATFORM=$PLATFORM"
echo "WORK=$WORK"

# 0. 把源码与 manifest 复制到纯英文工作区
rm -rf "$WORK"
mkdir -p "$WORK/src" "$OUT/classes" "$OUT/gen" "$OUT/dex" "$OUT/apk"
cp -r "$APP/src/main/java/." "$WORK/src/"
cp "$APP/src/main/AndroidManifest.xml" "$WORK/AndroidManifest.xml"
# v3.24：res/xml/accessibility_config.xml（无障碍服务 canTakeScreenshot 声明）需要编译进 APK
if [ -d "$APP/src/main/res" ]; then
    cp -r "$APP/src/main/res" "$WORK/res"
fi

# 1. aapt2 link：文本 manifest -> 合法二进制 AndroidManifest.xml，生成基础 APK + R.java
RES_ARGS=""
if [ -d "$WORK/res" ] && [ -n "$(find "$WORK/res" -type f 2>/dev/null)" ]; then
    "$BUILDTOOLS/aapt2.exe" compile --dir "$WORK/res" -o "$OUT/res.zip"
    RES_ARGS="$OUT/res.zip"
fi
"$BUILDTOOLS/aapt2.exe" link \
    -o "$OUT/apk/base.apk" \
    $RES_ARGS \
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
cd -

# 3. d8 转 dex（直接调主类，绕开 .bat 的 JAVA_HOME 问题）
"$JDK/bin/java.exe" -cp "$BUILDTOOLS/lib/d8.jar" com.android.tools.r8.D8 \
    --lib "$PLATFORM/android.jar" \
    --min-api 21 --output "$OUT/dex" $(find "$OUT/classes" -name "*.class")

# 4. 把 classes.dex 塞进基础 APK（Python zipfile，环境无 zip 命令）
"$PY" -c "
import zipfile
apk = r'$OUT/apk/base.apk'
dex = r'$OUT/dex/classes.dex'
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print('dex added')
"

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
