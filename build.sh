#!/usr/bin/env bash
# Builds build/phonecam.apk with plain SDK tools: no Gradle, no libraries. Needs JDK 17+ and Android SDK 36.
# Signing: PHONECAM_KEYSTORE / PHONECAM_KEYPASS for a release, otherwise the local debug key.
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"; BT="$SDK/build-tools/36.0.0"; JAR="$SDK/platforms/android-36/android.jar"
command -v javac >/dev/null || export JAVA_HOME="$HOME/jdk-21" PATH="$HOME/jdk-21/bin:$PATH"
OUT=build/apk; rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" "$OUT/res.zip" -I "$JAR" --manifest AndroidManifest.xml -A assets --java "$OUT/gen"
javac -source 8 -target 8 -Xlint:-options -Xlint:-deprecation -bootclasspath "$JAR" -cp "$BT/core-lambda-stubs.jar" -d "$OUT/classes" \
  $(find src "$OUT/gen" -name '*.java')
"$BT/d8" --release --min-api 30 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
jar -uf0M "$OUT/unsigned.apk" -C "$OUT/dex" classes.dex
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
export PC_PASS="${PHONECAM_KEYPASS:-android}"
"$BT/apksigner" sign --ks "${PHONECAM_KEYSTORE:-$HOME/.android/debug.keystore}" --ks-pass env:PC_PASS --key-pass env:PC_PASS \
  --out build/phonecam.apk "$OUT/aligned.apk"
echo "built $PWD/build/phonecam.apk ($(stat -c %s build/phonecam.apk) bytes)"
