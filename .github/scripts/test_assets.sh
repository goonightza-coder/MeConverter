#!/bin/bash
# 3.30: test videos for the emulator test, made in the build job so the test is built once with them
set -e
command -v ffmpeg > /dev/null || { sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg > /dev/null; }
T=app/src/androidTest/assets; mkdir -p $T
G="-c:v libx264 -preset veryfast -pix_fmt yuv420p -c:a aac -b:a 128k -ac 2 -shortest"
clip() { ffmpeg -v error -y -f lavfi -i "$1" -f lavfi -i "sine=frequency=$2:duration=$3:sample_rate=48000" -b:v $4 $G "${@:6}" $T/$5; }
clip "testsrc2=size=960x540:rate=30:duration=8" 440 8 5M a.mp4 -metadata location=+13.7563+100.5018/ -metadata creation_time=2024-05-01T08:30:00Z
ffmpeg -v error -y -f lavfi -i "testsrc2=size=1360x780:rate=60:duration=5" -f lavfi -i "sine=frequency=300:duration=5:sample_rate=48000" -vf "crop=1280:720:40+30*sin(n*1.9):30+25*cos(n*2.7),noise=alls=22:allf=t+u,format=yuv420p" -c:v libx264 -preset veryfast -b:v 14M -c:a aac -b:a 128k -ac 2 -shortest $T/b.mp4
clip "testsrc2=size=640x360:rate=30:duration=5" 500 5 3M c.mp4
clip "testsrc2=size=640x360:rate=30:duration=5" 600 5 120k e.mp4
for k in 1 2 3 4; do clip "testsrc2=size=640x360:rate=30:duration=4,hue=h=$((k*70))" $((300+k*50)) 4 3M q$k.mp4; done
# portrait phone video (rotation 90)
ffmpeg -v error -y -f lavfi -i "testsrc2=size=1280x720:rate=30:duration=5" -f lavfi -i "sine=frequency=350:duration=5:sample_rate=48000" -c:v libx264 -preset veryfast -b:v 6M -pix_fmt yuv420p -c:a aac -b:a 128k -ac 2 -shortest /tmp/p0.mp4
ffmpeg -v error -y -display_rotation 90 -i /tmp/p0.mp4 -c copy $T/p.mp4 || ffmpeg -v error -y -i /tmp/p0.mp4 -c copy -metadata:s:v:0 rotate=90 $T/p.mp4
# HDR (HLG, 10-bit HEVC)
ffmpeg -v error -y -f lavfi -i "testsrc2=size=1280x720:rate=30:duration=4" -f lavfi -i "sine=frequency=380:duration=4:sample_rate=48000" -vf format=yuv420p10le -c:v libx265 -preset ultrafast -b:v 6M \
  -color_primaries bt2020 -color_trc arib-std-b67 -colorspace bt2020nc -x265-params "log-level=error:colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc" -tag:v hvc1 -c:a aac -b:a 128k -ac 2 -shortest $T/h.mp4
# longer videos for pieces and resume (the test makes pieces of 6 s); a keyframe every second, like phone cameras
clip "testsrc2=size=320x180:rate=30:duration=20" 420 20 1M l.mp4 -g 30
# the same clip with another picture from 11 to 16 s (3.24: a finished file whose third piece is not its original's)
clip "testsrc2=size=320x180:rate=30:duration=20,negate=enable='between(t,11,15.98)'" 420 20 1M l_alt.mp4 -g 30
clip "testsrc=size=320x180:rate=30:duration=20" 460 20 1M l2.mp4 -g 30
clip "testsrc2=size=320x180:rate=30:duration=50" 380 50 600k md.mp4 -g 30
# a keyframe every 5 seconds only, as many films have, and a picture that is another one every 4 frames, so that a picture
# read 167 ms late is seen to be wrong (3.33)
clip "nullsrc=size=4x4:rate=30:duration=51,format=yuv444p,geq=lum='30+190*mod(abs(sin((X+1)*12.9898+(Y+1)*78.233+floor(N/4)*37.719)*43758.5453),1)':cb=128:cr=128,scale=320:180:flags=neighbor,setsar=1,format=yuv420p" 385 51 700k mdk.mp4 -g 150 -keyint_min 150 -sc_threshold 0 -minrate 700k -maxrate 700k -bufsize 700k -x264-params nal-hrd=cbr
# 3.26: a moving picture (every moment looks different) with a sound whose loudness moves, and the same file with
# times of its own: picture 0.2 s after the sound; sound 0.3 s after the picture; edits Android does not follow
ffmpeg -v error -y -f lavfi -i "mandelbrot=size=320x180:rate=30:maxiter=200:end_scale=0.002" -f lavfi -i "aevalsrc='0.5*sin(2*PI*440*t)*(0.05+0.95*gt(mod(t,1.7),0.8))*(0.4+0.6*gt(mod(t,4.1),2))':s=48000" -t 20 -c:v libx264 -pix_fmt yuv420p -b:v 1500k -g 30 -bf 3 -c:a aac -b:a 128k -ac 2 $T/mv.mp4
ffmpeg -v error -y -itsoffset 0.2 -i $T/mv.mp4 -i $T/mv.mp4 -map 0:v -map 1:a -c copy $T/mvl.mp4
ffmpeg -v error -y -i $T/mv.mp4 -itsoffset 0.3 -i $T/mv.mp4 -map 0:v -map 1:a -c copy $T/mva.mp4
python3 .github/scripts/edts.py $T/mv.mp4 $T/mve.mp4 0.1 6 6
python3 .github/scripts/edts.py $T/mv.mp4 $T/mvc.mp4 0 6 9
# a downloaded-style .mp4 in fragments (no index of the whole file at the start)
ffmpeg -hide_banner -loglevel error -y -i $T/l.mp4 -c copy -movflags frag_keyframe+default_base_moof+global_sidx $T/fr.mp4
# 3.16: a file trimmed without making it again (hidden start, edit list), like a gallery's quick trim
ffmpeg -hide_banner -loglevel error -y -ss 2.9 -i $T/l.mp4 -c copy $T/lt.mp4
clip "testsrc2=size=320x180:rate=30:duration=20,hue=h=120" 520 20 1M l3.mp4 -g 30
# a still screen (stored frames that repeat the one before are tiny): pieces get fewer frames
clip "color=c=0x303840:size=640x360:rate=30:duration=20" 300 20 200k st.mp4 -g 30
clip "testsrc2=size=640x360:rate=30:duration=4,hue=h=300" 640 4 3M s.mp4
clip "testsrc2=size=640x360:rate=30:duration=5,hue=h=160" 660 5 3M m.mp4
clip "testsrc2=size=640x360:rate=30:duration=5,hue=h=230" 680 5 3M r.mp4
clip "testsrc2=size=1920x1080:rate=30:duration=4" 720 4 12M hd.mp4
# a "new video" for the prompt on Home (big enough to be worth converting)
clip "testsrc2=size=960x540:rate=30:duration=6,hue=h=40" 700 6 6M n.mp4
# a video that belongs to another app (pushed by the shell), for deleting the original in the background
ffmpeg -v error -y -f lavfi -i "testsrc2=size=640x360:rate=30:duration=5,hue=h=200" -f lavfi -i "sine=frequency=610:duration=5:sample_rate=48000" -c:v libx264 -preset veryfast -b:v 3M -pix_fmt yuv420p -c:a aac -b:a 128k -ac 2 -shortest /tmp/owned_o.mp4
# 3.33: another one, for replacing it while the app is not on the screen
ffmpeg -v error -y -f lavfi -i "testsrc2=size=640x360:rate=30:duration=5,hue=h=100" -f lavfi -i "sine=frequency=560:duration=5:sample_rate=48000" -c:v libx264 -preset veryfast -b:v 3M -pix_fmt yuv420p -c:a aac -b:a 128k -ac 2 -shortest /tmp/owned_2.mp4
ffmpeg -v error -y -f lavfi -i "testsrc2=size=640x360:rate=30:duration=5,hue=h=20" -f lavfi -i "sine=frequency=530:duration=5:sample_rate=48000" -c:v libx264 -preset veryfast -b:v 3M -pix_fmt yuv420p -c:a aac -b:a 128k -ac 2 -shortest /tmp/owned_3.mp4
# pixels that are not square (a film from a DVD): 360x288 stored, 524x288 shown
clip "testsrc2=size=360x288:rate=30:duration=20,setsar=16/11" 470 20 1500k sar.mp4 -g 30
# a wide picture with black bars; the same with something in the lower bar from 9.2 to 10.8 s, between the places the
# analysis looks at (subtitles); two sound tracks
clip "testsrc2=size=640x264:rate=30:duration=20,pad=640:360:0:48:black" 450 20 2M barn.mp4 -g 30
clip "testsrc2=size=640x264:rate=30:duration=20,pad=640:360:0:48:black,drawbox=x=220:y=326:w=200:h=18:color=white:t=fill:enable='between(t,9.2,10.8)'" 455 20 2M bars.mp4 -g 30
ffmpeg -v error -y -i $T/s.mp4 -f lavfi -i "sine=frequency=800:duration=4:sample_rate=48000" -map 0:v -map 0:a -map 1:a -c:v copy -c:a:0 copy -c:a:1 aac $T/two.mp4
ffprobe -v error -show_entries stream_side_data=rotation:stream=color_transfer -of compact $T/p.mp4 $T/h.mp4 || true; ffprobe -v error -show_entries format_tags -of compact $T/a.mp4 || true
ls -la $T
mkdir -p rel && cp /tmp/owned_*.mp4 rel/
