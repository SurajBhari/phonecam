#!/usr/bin/env bash
# Builds PhoneCam.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Needs: JDK (javac, keytool), Android build-tools and platforms;android-35.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_SDK:-C:/android-sdk}"
BT="$SDK/build-tools/36.0.0"
JAR="$SDK/platforms/android-35/android.jar"
OUT=build
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/gen" "$OUT/dex"

"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$OUT/unsigned.apk" \
  --java "$OUT/gen" --min-sdk-version 24 --target-sdk-version 34 \
  --version-code "${VERSION_CODE:-2}" --version-name "${VERSION_NAME:-1.1.0}" "$OUT/res.zip"

javac -nowarn -Xlint:-options --release 11 -encoding UTF-8 -classpath "$JAR" \
  -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')

"$BT/d8.bat" --release --min-api 24 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# add classes.dex at the zip root
python -c "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],'a'); z.write(sys.argv[2],'classes.dex'); z.close()" \
  "$OUT/unsigned.apk" "$OUT/dex/classes.dex"

"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS=phonecam.keystore
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass phonecam -keypass phonecam -alias phonecam \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=PhoneCam" >/dev/null
fi
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass pass:phonecam --key-pass pass:phonecam \
  --out ../dist/PhoneCam.apk "$OUT/aligned.apk"
"$BT/apksigner.bat" verify ../dist/PhoneCam.apk
echo "Built ../dist/PhoneCam.apk"
