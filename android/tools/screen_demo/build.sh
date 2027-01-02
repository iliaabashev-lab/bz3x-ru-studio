#!/usr/bin/env bash
# Сборка примера без Gradle: build.sh <куда положить APK>
set -eu
cd "$(dirname "$0")"; T=$(mktemp -d); BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1); JAR=$(ls -d "$ANDROID_HOME"/platforms/android-3[0-9]/android.jar | sort -V | tail -1)
javac -source 11 -target 11 -nowarn -classpath "$JAR" -d "$T/c" *.java 2>&1 | grep -v "^warning\|^Note" || true
"$BT/d8" --min-api 30 --lib "$JAR" --output "$T" $(find "$T/c" -name '*.class')
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$T/u.apk"
(cd "$T" && zip -q u.apk classes.dex)
"$BT/zipalign" -f 4 "$T/u.apk" "$T/a.apk"
keytool -genkeypair -keystore "$T/k.jks" -alias d -keyalg RSA -keysize 2048 -validity 1000 -storepass 123456 -dname CN=demo 2> /dev/null
"$BT/apksigner" sign --ks "$T/k.jks" --ks-pass pass:123456 --out "$1" "$T/a.apk"
