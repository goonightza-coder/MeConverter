#!/bin/bash
# Emulator test: installs the optimised release build and its test, runs SmokeTest, collects report, screenshots, logs.
mkdir -p smoke-out
PKG=com.goonightza.meconverter
{ adb shell getprop ro.product.cpu.abilist; adb shell getprop ro.dalvik.vm.native.bridge; adb shell ls /system/bin/ | grep -i -E "ndk_translation|houdini"; } > smoke-out/abis.txt 2>&1
# a clean start even if the emulator image kept something from before
adb uninstall $PKG > /dev/null 2>&1; adb uninstall $PKG.test > /dev/null 2>&1
adb shell rm -rf /sdcard/Movies/MCTest /sdcard/Movies/MeConverter /sdcard/Android/media/$PKG > /dev/null 2>&1
adb install -r -g rel/app-release.apk > smoke-out/install.txt 2>&1 && adb install -r -g rel/app-release-androidTest.apk >> smoke-out/install.txt 2>&1 \
  || { echo "install failed" > smoke-out/instrument.txt; cat smoke-out/install.txt smoke-out/abis.txt; exit 0; }
adb logcat -c || true
adb logcat -v time > smoke-out/logcat.txt 2>&1 & LP=$!
# the ARM FFmpeg program, run directly from the app's library folder
# "Media management" for the delete-original test (what the user allows once in Settings)
adb shell dumpsys deviceidle whitelist +$PKG >> smoke-out/install.txt 2>&1   # as if "run in background" was allowed
adb shell appops set $PKG MANAGE_MEDIA allow >> smoke-out/install.txt 2>&1; adb shell appops get $PKG MANAGE_MEDIA >> smoke-out/install.txt 2>&1
adb shell mkdir -p /sdcard/Movies/MCOwned && for o in o 2 3; do adb push rel/owned_$o.mp4 /sdcard/Movies/MCOwned/owned_$o.mp4 >> smoke-out/install.txt 2>&1; done
D=$(adb shell pm path $PKG | head -1 | tr -d '\r' | sed 's/^package://; s/base\.apk$//')
adb shell ls -la "${D}lib/arm64/" > smoke-out/ffmpeg_shell.txt 2>&1
adb shell "${D}lib/arm64/libffmpeg.so" -hide_banner -version 2>&1 | head -5 >> smoke-out/ffmpeg_shell.txt
# two tiers: a quick check first (minutes); the full test runs only if it passes
echo "=== quick start $(date +%T)"
timeout 900 adb shell am instrument -w -r -e class $PKG.SmokeTest#quick $PKG.test/androidx.test.runner.AndroidJUnitRunner > smoke-out/quick.txt 2>&1
echo "=== quick end $(date +%T)"; tail -8 smoke-out/quick.txt
adb root > /dev/null 2>&1; sleep 2; adb pull /data/data/$PKG/files/smoke smoke-out/smoke_quick > /dev/null 2>&1
# adb restarted as root: the log reader stopped with it
kill $LP 2>/dev/null; adb logcat -v time > smoke-out/logcat_full.txt 2>&1 & LP=$!
if grep -q "OK (1 test)" smoke-out/quick.txt; then
  echo "=== full start $(date +%T)"
  # the sections of this machine (ONLY, from the workflow)
  echo "sections: ${ONLY:-all}"
  timeout 3000 adb shell am instrument -w -r ${ONLY:+-e only $ONLY} -e class $PKG.SmokeTest#full $PKG.test/androidx.test.runner.AndroidJUnitRunner > smoke-out/full.txt 2>&1
  echo "=== full end $(date +%T)"; tail -8 smoke-out/full.txt
else echo "quick test failed: full test not run" > smoke-out/full.txt; fi
kill $LP 2>/dev/null
adb root > /dev/null 2>&1; sleep 3
adb pull /data/data/$PKG/files/smoke smoke-out/smoke > /dev/null 2>&1
adb pull /data/data/$PKG/files/crash smoke-out/crash > /dev/null 2>&1
sha256sum rel/*.apk > smoke-out/apks.txt 2>&1; adb shell getprop ro.build.version.release >> smoke-out/apks.txt
# 3.30: every class of the app loaded and started on this Android, in a process of its own (3.29: one class of the
# shipped app was refused by Android, so nothing could be converted). After the reports are saved: a new test run
# starts by clearing them
timeout 600 adb shell am instrument -w -r -e class $PKG.SmokeTest#classes $PKG.test/androidx.test.runner.AndroidJUnitRunner > smoke-out/classes.txt 2>&1
tail -12 smoke-out/classes.txt
cat smoke-out/logcat_full.txt >> smoke-out/logcat.txt 2>/dev/null; rm -f smoke-out/logcat_full.txt
grep -E "MCTEST|AndroidRuntime|FATAL|ActivityTaskManager|$PKG" smoke-out/logcat.txt | tail -4000 > smoke-out/logcat_app.txt
gzip -9 -f smoke-out/logcat.txt
cat smoke-out/smoke/report.txt 2>/dev/null | tail -80
exit 0
