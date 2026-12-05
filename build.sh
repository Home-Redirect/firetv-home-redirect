#!/bin/bash
# Builds Home Redirect without Gradle. Needs: aapt, javac (JDK 11+), dx/dalvik-exchange,
# zipalign, apksigner, keytool, and an android.jar for API 30 (set ANDROID_JAR).
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_JAR="${ANDROID_JAR:-$HOME/android-30/android.jar}"
DX="$(command -v dalvik-exchange || command -v dx)"
rm -rf build && mkdir -p build/gen build/classes
aapt package -f -m -J build/gen -M AndroidManifest.xml -S res -I "$ANDROID_JAR" -F build/unsigned.apk
javac --release 8 -encoding UTF-8 -g:none -Xlint:-options -classpath "$ANDROID_JAR" -d build/classes $(find src build/gen -name "*.java")
"$DX" --dex --no-locals --output=build/classes.dex build/classes
(cd build && aapt add unsigned.apk classes.dex >/dev/null)
zipalign -f 4 build/unsigned.apk build/aligned.apk
KS="${KEYSTORE:-release.keystore}"; PASS="${KEYSTORE_PASS:-homeredirect}"
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass "$PASS" -keypass "$PASS" \
    -alias key -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Home Redirect"
apksigner sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" --out home-redirect.apk build/aligned.apk
apksigner verify home-redirect.apk && echo "Built home-redirect.apk"
