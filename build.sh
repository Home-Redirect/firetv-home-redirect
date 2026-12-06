#!/bin/bash
# Builds Home Redirect without Gradle. Needs: aapt, javac (JDK 11+), dx/dalvik-exchange,
# zipalign, apksigner, keytool, an android.jar for API 30 (set ANDROID_JAR), and the Android NDK
# for the fast Home helper (found under $ANDROID_SDK/ndk, or set NDK_BIN to its toolchain's bin folder).
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_JAR="${ANDROID_JAR:-$HOME/android-30/android.jar}"
DX="$(command -v dalvik-exchange || command -v dx)"
SDK="${ANDROID_SDK:-${ANDROID_HOME:-${LOCALAPPDATA:-$HOME}/Android/Sdk}}"
NDK_BIN="${NDK_BIN:-$(ls -d "$SDK"/ndk/*/toolchains/llvm/prebuilt/*/bin 2>/dev/null | sort -V | tail -1)}"
CC="$NDK_BIN/armv7a-linux-androideabi30-clang"; [ -f "$CC" ] || CC="$CC.cmd"
STRIP="$NDK_BIN/llvm-strip"; [ -f "$STRIP" ] || STRIP="$STRIP.exe"
[ -f "$CC" ] || { echo "Android NDK not found: set NDK_BIN" >&2; exit 1; }
rm -rf build && mkdir -p build/gen build/classes build/lib/armeabi-v7a
# The fast Home helper (native/homekeyd.c), a static ARM program. It goes in the APK as a "library"
# so Android unpacks it where the shell user can copy it from. API 30: an older target makes a
# static program that Fire OS 8 refuses ("TLS segment is underaligned").
"$CC" -O2 -static -Wall -Wextra -Werror -o build/lib/armeabi-v7a/libhomekeyd.so native/homekeyd.c
"$STRIP" build/lib/armeabi-v7a/libhomekeyd.so
aapt package -f -m -J build/gen -M AndroidManifest.xml -S res -I "$ANDROID_JAR" -F build/unsigned.apk
javac --release 8 -encoding UTF-8 -g:none -Xlint:-options -classpath "$ANDROID_JAR" -d build/classes $(find src build/gen -name "*.java")
"$DX" --dex --no-locals --output=build/classes.dex build/classes
(cd build && aapt add unsigned.apk classes.dex lib/armeabi-v7a/libhomekeyd.so >/dev/null)
zipalign -f 4 build/unsigned.apk build/aligned.apk
KS="${KEYSTORE:-release.keystore}"; PASS="${KEYSTORE_PASS:-homeredirect}"
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass "$PASS" -keypass "$PASS" \
    -alias key -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Home Redirect"
apksigner sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" --out home-redirect.apk build/aligned.apk
apksigner verify home-redirect.apk && echo "Built home-redirect.apk"
