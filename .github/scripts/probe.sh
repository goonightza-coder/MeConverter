#!/bin/bash
# Runs SVT-AV1 through each FFmpeg build at several picture sizes; records the exit code (139 = crash).
T=/data/local/tmp
adb push native/out/libffmpeg.so $T/ff_cur > /dev/null && adb shell chmod 755 $T/ff_cur
[ -f native-alt/out/libffmpeg.so ] && adb push native-alt/out/libffmpeg.so $T/ff_alt > /dev/null && adb shell chmod 755 $T/ff_alt
adb push /tmp/src.mp4 $T/src.mp4 > /dev/null
{
echo "abis: $(adb shell getprop ro.product.cpu.abilist)"
for b in cur alt; do
  adb shell "[ -x $T/ff_$b ]" || { echo "$b: missing"; continue; }
  echo "== $b: $(adb shell $T/ff_$b -hide_banner -version | head -1)"
  for s in 1280x720 720x1280 1080x1920 1920x1080 1088x1920 1000x562 640x360 360x640; do
    for f in yuv420p10le yuv420p; do
      R=$(adb shell "cd $T; timeout 300 ./ff_$b -hide_banner -v error -nostdin -i src.mp4 -t 1 -vf scale=$s,format=$f -c:v libsvtav1 -preset 10 -crf 40 -f null - > /dev/null 2>err.txt; echo \$?" | tr -d '\r')
      echo "$b $s $f exit=$R $(adb shell tail -1 $T/err.txt | tr -d '\r' | cut -c1-120)"
    done
  done
  for p in "asm=c" "asm=0" "lp=1"; do
    R=$(adb shell "cd $T; timeout 600 ./ff_$b -hide_banner -v error -nostdin -i src.mp4 -t 1 -vf scale=720x1280,format=yuv420p10le -c:v libsvtav1 -preset 10 -crf 40 -svtav1-params $p -f null - > /dev/null 2>err.txt; echo \$?" | tr -d '\r')
    echo "$b 720x1280 params $p exit=$R $(adb shell tail -1 $T/err.txt | tr -d '\r' | cut -c1-120)"
  done
done
} > probe.txt 2>&1
cat probe.txt
exit 0
