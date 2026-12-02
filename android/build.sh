#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${KEYSTORE:?Set the path to your own release keystore}" "${KS_PASS:?Set the keystore password}"
"${GRADLE:-./gradlew}" assembleRelease "$@"
echo "Release APK: $(ls build/outputs/apk/release/*.apk)"
