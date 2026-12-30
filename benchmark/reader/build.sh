#!/usr/bin/env bash
set -euo pipefail
tools="$ANDROID_HOME/build-tools/34.0.0"
platform="$ANDROID_HOME/platforms/android-34/android.jar"
out="$PWD/build-lab"
cd benchmark/reader
mkdir -p bin
javac -source 8 -target 8 -cp "$platform" -d bin Reader.java
"$tools/d8" --lib "$platform" --min-api 26 bin/com/raad/mangapop/fixture/*.class
"$tools/aapt" package -f -M AndroidManifest.xml -I "$platform" -F base.apk
zip -q base.apk classes.dex
"$tools/zipalign" -f 4 base.apk reader.apk
"$tools/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out "$out/reader.apk" reader.apk
"$tools/apksigner" verify "$out/reader.apk"
cd "$out"
sha256sum reader.apk | tee -a hashes.txt
