#!/bin/bash
set -e

cd "$(dirname "$0")"
./gradlew :app:assembleDebug
adb -s 192.168.53.178:5555 install -r app/build/outputs/apk/debug/app-debug.apk
