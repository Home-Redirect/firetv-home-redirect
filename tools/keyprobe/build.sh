#!/bin/bash
# Builds the Home key probe (a separate test app, package app.homeredirect.keyprobe).
# Same tools as the main build.sh. Signed with its own throwaway key, never release.keystore:
# it is a different app, so it installs next to Home Redirect without touching it.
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
KS=probe.keystore; PASS=keyprobe
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass "$PASS" -keypass "$PASS" \
    -alias key -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Home key probe"
apksigner sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" --out home-key-probe.apk build/aligned.apk
apksigner verify home-key-probe.apk && echo "Built home-key-probe.apk"
