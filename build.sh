#!/usr/bin/env bash
# Builds the APK using JDK 17 + Gradle from nix, the Android SDK in /data/android-sdk,
# and a Gradle cache on /data. Usage: ./build.sh [gradle tasks...]  (default: test assembleRelease)
set -euo pipefail
cd "$(dirname "$0")"
export ANDROID_HOME="${ANDROID_HOME:-/data/android-sdk}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-/data/.gradle}"
TASKS="${*:-:proto:test assembleRelease}"
nix-shell -p jdk17 gradle --run "gradle --no-daemon $TASKS"
echo "APK: $(pwd)/app/build/outputs/apk/release/app-release.apk"
