#!/bin/bash
# Emulator test: installs the optimised release build and its test, runs SmokeTest, collects report, screenshots, logs.
mkdir -p smoke-out
PKG=com.goonightza.meconverter
{ adb shell getprop ro.product.cpu.abilist; adb shell getprop ro.dalvik.vm.native.bridge; adb shell ls /system/bin/ | grep -i -E "ndk_translation|houdini"; } > smoke-out/abis.txt 2>&1
adb install -r -g rel/app-release.apk > smoke-out/install.txt 2>&1 && adb install -r -g rel/app-release-androidTest.apk >> smoke-out/install.txt 2>&1 \
  || { echo "install failed" > smoke-out/instrument.txt; cat smoke-out/install.txt smoke-out/abis.txt; exit 0; }
adb logcat -c || true
adb logcat -v time > smoke-out/logcat.txt 2>&1 & LP=$!
# the ARM FFmpeg program, run directly from the app's library folder
# "Media management" for the delete-original test (what the user allows once in Settings)
adb shell appops set $PKG MANAGE_MEDIA allow >> smoke-out/install.txt 2>&1; adb shell appops get $PKG MANAGE_MEDIA >> smoke-out/install.txt 2>&1
adb shell mkdir -p /sdcard/Movies/MCOwned && adb push /tmp/owned_o.mp4 /sdcard/Movies/MCOwned/owned_o.mp4 >> smoke-out/install.txt 2>&1
D=$(adb shell pm path $PKG | head -1 | tr -d '\r' | sed 's/^package://; s/base\.apk$//')
adb shell ls -la "${D}lib/arm64/" > smoke-out/ffmpeg_shell.txt 2>&1
adb shell "${D}lib/arm64/libffmpeg.so" -hide_banner -version 2>&1 | head -5 >> smoke-out/ffmpeg_shell.txt
echo "=== instrument start $(date +%T)"
timeout 4800 adb shell am instrument -w -r -e class $PKG.SmokeTest $PKG.test/androidx.test.runner.AndroidJUnitRunner > smoke-out/instrument.txt 2>&1
echo "=== instrument end $(date +%T)"
kill $LP 2>/dev/null
tail -30 smoke-out/instrument.txt
adb root > /dev/null 2>&1; sleep 3
adb pull /data/data/$PKG/files/smoke smoke-out/smoke > /dev/null 2>&1
adb pull /data/data/$PKG/files/crash smoke-out/crash > /dev/null 2>&1
grep -E "MCTEST|AndroidRuntime|FATAL|$PKG" smoke-out/logcat.txt | tail -3000 > smoke-out/logcat_app.txt
gzip -9 -f smoke-out/logcat.txt
cat smoke-out/smoke/report.txt 2>/dev/null | tail -80
exit 0
