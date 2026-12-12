#!/usr/bin/env bash
# 电视流量守卫打包脚本：不用 Gradle，aapt2 + javac + d8 + apksigner。
# 需要：JDK 17（JAVA_HOME）、Android SDK（ANDROID_HOME，含 build-tools 和 android-34 平台）
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:?请先设置 JAVA_HOME 指向 JDK 17}"
ANDROID_HOME="${ANDROID_HOME:?请先设置 ANDROID_HOME 指向 Android SDK}"
BT="$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)"
ANDROID_JAR=""
for p in "$ANDROID_HOME"/platforms/android-34*/android.jar "$ANDROID_HOME/platforms/android-28/android.jar"; do
  [ -f "$p" ] && ANDROID_JAR="$p" && break
done
[ -n "$ANDROID_JAR" ] || { echo "找不到 android-34 平台的 android.jar"; exit 1; }

export PATH="$JAVA_HOME/bin:$PATH"
rm -rf build && mkdir -p build/gen build/classes build/dex

echo "== 编译资源 =="
"$BT/aapt2" compile --dir app/src/main/res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 23 --target-sdk-version 34 \
  --version-code 10 --version-name 1.6.2 \
  build/res.zip

echo "== 编译源码 =="
find app/src/main/java build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d build/classes @build/sources.txt

echo "== 转 dex =="
"$BT/d8" --lib "$ANDROID_JAR" --min-api 23 --output build/dex \
  $(find build/classes -name '*.class')

echo "== 打包签名 =="
cd build/dex && zip -q ../unsigned.apk classes.dex && cd ../..
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=TV Traffic Guard, O=Open Source, C=CN" >/dev/null 2>&1
fi
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "build/tv-traffic-guard.apk" build/aligned.apk
"$BT/apksigner" verify "build/tv-traffic-guard.apk"
echo "完成：build/tv-traffic-guard.apk"
