#!/bin/sh
# Builds remap.apk. Needs a JDK (JAVA_HOME) + the Android SDK (ANDROID_SDK, default ~/android-sdk) (platforms;android-34, build-tools;34.0.0).
# Signing key: ~/.android/remap.keystore (made on first build, NOT in git; keep it, or a
# reinstall needs an uninstall first).
set -e
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_SDK:-$HOME/android-sdk}"; BT="$SDK/build-tools/34.0.0"; JAR="$SDK/platforms/android-34/android.jar"
KS="${KEYSTORE:-$HOME/.android/remap.keystore}"
rm -rf build && mkdir -p build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o build/unsigned.apk \
  --java build/gen build/res.zip
javac --release 11 -cp "$JAR" -d build/classes build/gen/io/github/firetvremap/R.java \
  src/io/github/firetvremap/*.java
"$BT/d8" --min-api 30 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -alias remap -keyalg RSA -keysize 2048 \
  -validity 10000 -storepass android -keypass android -dname "CN=remap" >/dev/null
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out build/remap.apk build/aligned.apk
echo "built build/remap.apk"
