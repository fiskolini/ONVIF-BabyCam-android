#!/usr/bin/env bash
# Builds BabyCam.apk without Gradle.
# Needs: JDK, aapt2, d8 or dx (dalvik-exchange), zipalign, apksigner, android.jar (API 23+).
# Ubuntu/Debian: apt install android-sdk-platform-23 android-sdk-build-tools dalvik-exchange apksigner openjdk-17-jdk
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_JAR="${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}"
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== resources"
aapt2 compile --dir res -o "$OUT/res/res.zip"
aapt2 link -o "$OUT/base.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
  --java "$OUT/gen" "$OUT/res/res.zip" --min-sdk-version 23 --target-sdk-version 30 \
  --version-code 3 --version-name 3.0

echo "== java"
javac -source 8 -target 8 -encoding UTF-8 -Xlint:-options -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')

echo "== dex"
if command -v d8 >/dev/null; then
  d8 --min-api 23 --lib "$ANDROID_JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
else
  dalvik-exchange --dex --min-sdk-version=23 --output="$OUT/dex/classes.dex" "$OUT/classes"
fi

echo "== package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -j ../unsigned.apk classes.dex)
zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS="${KEYSTORE:-babycam.keystore}"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass babycam -keypass babycam -alias babycam \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=BabyCam" >/dev/null 2>&1
fi
apksigner sign --ks "$KS" --ks-pass pass:babycam --key-pass pass:babycam --ks-key-alias babycam \
  --out BabyCam.apk "$OUT/aligned.apk"
apksigner verify BabyCam.apk && echo "== OK: $(pwd)/BabyCam.apk"
