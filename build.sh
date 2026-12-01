#!/usr/bin/env bash
set -euo pipefail

source_root="$(cd "$(dirname "$0")" && pwd)"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
: "${sdk_root:?Set ANDROID_SDK_ROOT to the Android SDK directory.}"
: "${EXIF_SIGNING_STORE:?Set EXIF_SIGNING_STORE to your APK signing keystore path.}"
: "${EXIF_SIGNING_ALIAS:?Set EXIF_SIGNING_ALIAS to the signing key alias.}"

build_tools="$sdk_root/build-tools/35.0.0"
android_jar="$sdk_root/platforms/android-35/android.jar"
app_source="$source_root/app/src/main"
output="$source_root/build"
mkdir -p "$output/classes" "$output/dex"

"$build_tools/aapt2" compile --dir "$app_source/res" -o "$output/resources.zip"
"$build_tools/aapt2" link -I "$android_jar" --manifest "$app_source/AndroidManifest.xml" \
  -o "$output/unsigned.apk" "$output/resources.zip"
javac --release 17 -encoding UTF-8 -cp "$android_jar" -d "$output/classes" \
  "$app_source"/java/com/exifcopy/mobile/*.java
jar --create --file "$output/classes.jar" -C "$output/classes" .
"$build_tools/d8" --release --min-api 30 --lib "$android_jar" \
  --output "$output/dex" "$output/classes.jar"
zip -q -j "$output/unsigned.apk" "$output/dex/classes.dex"
"$build_tools/zipalign" -f 4 "$output/unsigned.apk" "$output/aligned.apk"
"$build_tools/apksigner" sign --ks "$EXIF_SIGNING_STORE" --ks-key-alias "$EXIF_SIGNING_ALIAS" \
  --v4-signing-enabled false --out "$output/EXIF-Copy-Android.apk" "$output/aligned.apk"
"$build_tools/apksigner" verify "$output/EXIF-Copy-Android.apk"
