#!/bin/bash
# Builds LiberatedFrame without Gradle: aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner.
#
# Requirements:
#   - JDK 17+ on PATH
#   - Android SDK with build-tools 35.0.0+ and platforms;android-34
#     (e.g. `sdkmanager "build-tools;35.0.0" "platforms;android-34"`)
#   - ANDROID_HOME pointing at the SDK (defaults to ~/Library/Android/sdk)
#
# Signing: a keystore is generated on first build (release.keystore, never commit it).
# Updating an installed app requires signing with the SAME keystore — back it up.
set -e
cd "$(dirname "$0")"

ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$ANDROID_HOME/build-tools/35.0.0"
PLAT="$ANDROID_HOME/platforms/android-34/android.jar"
KS_PASS="${KEYSTORE_PASS:-albumframe}"

[ -x "$BT/aapt2" ] || { echo "error: build-tools 35.0.0 not found under $ANDROID_HOME"; exit 1; }
[ -f "$PLAT" ] || { echo "error: platforms;android-34 not found under $ANDROID_HOME"; exit 1; }

rm -rf obj obj.jar dexout out; mkdir -p obj dexout out

echo "== aapt2 compile =="
# res/xml/device_admin.xml has to be a compiled resource, because the manifest
# points the device admin receiver at @xml/device_admin and link resolves it here.
"$BT/aapt2" compile --dir res -o out/res.zip

echo "== aapt2 link =="
"$BT/aapt2" link -o out/base.apk --manifest AndroidManifest.xml -I "$PLAT" \
  --min-sdk-version 23 --target-sdk-version 23 out/res.zip

echo "== javac =="
javac --release 8 -Xlint:-options -cp "$PLAT" -d obj $(find src -name '*.java')

echo "== d8 =="
jar cf obj.jar -C obj .
"$BT/d8" --release --min-api 23 --lib "$PLAT" --output dexout obj.jar

echo "== package =="
cp out/base.apk out/unsigned.apk
cd dexout && zip -q ../out/unsigned.apk classes.dex && cd ..

echo "== zipalign + sign =="
"$BT/zipalign" -f 4 out/unsigned.apk out/aligned.apk
if [ ! -f release.keystore ]; then
  echo "== generating signing keystore (KEEP IT SAFE, NEVER COMMIT IT) =="
  keytool -genkeypair -keystore release.keystore -alias albumframe \
    -storepass "$KS_PASS" -keypass "$KS_PASS" -keyalg RSA -validity 10950 \
    -dname "CN=LiberatedFrame" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks release.keystore --ks-pass "pass:$KS_PASS" \
  --out out/liberatedframe.apk out/aligned.apk
rm -f out/base.apk out/res.zip out/unsigned.apk out/aligned.apk out/liberatedframe.apk.idsig

echo "== done =="
ls -la out/liberatedframe.apk
