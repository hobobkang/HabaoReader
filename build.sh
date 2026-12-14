#!/usr/bin/env bash
# Manual build (no Gradle): aapt2 + javac + d8 + zipalign + apksigner.
# Toolchain expected at ../android-toolchain (JDK 17 + SDK platform-34/build-tools 34),
# or set JAVA_HOME / ANDROID_HOME.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$PWD/../android-toolchain/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-$PWD/../android-toolchain/sdk}"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
export PATH="$JAVA_HOME/bin:$PATH"
export _JAVA_OPTIONS="${_JAVA_OPTIONS:--Xmx640m}"

rm -rf build && mkdir -p build/compiled build/gen build/classes build/dex

echo "== aapt2 compile/link =="
"$BT/aapt2" compile --dir res -o build/compiled/res.zip
"$BT/aapt2" link -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  -A assets \
  --java build/gen \
  build/compiled/res.zip

echo "== javac =="
find src build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -cp "$ANDROID_JAR:libs/pdfbox-aar/classes.jar:libs/junrar-8.1.2.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar:libs/slf4j-api-1.7.36.jar" \
  -d build/classes @build/sources.txt

echo "== d8 =="
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output build/dex \
  $(find build/classes -name '*.class') \
  libs/pdfbox-aar/classes.jar \
  libs/bcprov-jdk15to18-1.72.jar \
  libs/bcpkix-jdk15to18-1.72.jar \
  libs/bcutil-jdk15to18-1.72.jar \
  libs/junrar-8.1.2.jar \
  libs/slf4j-api-1.7.36.jar \
  libs/commons-compress-1.21.jar \
  libs/xz-1.9.jar
ls -lh build/dex

echo "== package =="
cp build/unsigned.apk build/with-dex.apk
(cd build/dex && zip -q ../with-dex.apk classes*.dex)
"$BT/zipalign" -f 4 build/with-dex.apk build/aligned.apk

if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=WatermelonReader Debug,O=Kang,C=TW"
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out HabaoReader-v1.23.apk build/aligned.apk
"$BT/apksigner" verify --verbose HabaoReader-v1.23.apk
mkdir -p ../your_files
cp HabaoReader-v1.23.apk ../your_files/HabaoReader-v1.23.apk
ls -lh HabaoReader-v1.23.apk
sha256sum HabaoReader-v1.23.apk
