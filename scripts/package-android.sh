#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../Android"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 installation}"
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${MANGA_ANDROID_KEYSTORE:?Set MANGA_ANDROID_KEYSTORE to your private release keystore}"
: "${MANGA_ANDROID_STORE_PASSWORD:?Set MANGA_ANDROID_STORE_PASSWORD}"
: "${MANGA_ANDROID_KEY_PASSWORD:?Set MANGA_ANDROID_KEY_PASSWORD}"
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
./gradlew --console=plain testDebugUnitTest lintRelease assembleRelease
apk=app/build/outputs/apk/release/app-release.apk
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose "$apk"
mkdir -p ../Deliverables
cp "$apk" ../Deliverables/ChasingManga-0.4.5-Android.apk
(cd ../Deliverables && shasum -a 256 ChasingManga-0.4.5-Android.apk > ChasingManga-0.4.5-Android.apk.sha256)
