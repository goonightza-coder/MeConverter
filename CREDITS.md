# Credits and licences

MeConverter's own code: © goonightza-coder.

The app runs the FFmpeg program as a separate process (`libffmpeg.so` in the APK). It is built from unmodified
sources by `.github/scripts/build_ffmpeg.sh`, which names the exact versions and options, so anyone can rebuild or
replace it. The build is LGPL-only: no `--enable-gpl`, no x264, x265, vidstab or other GPL parts.

| Part | Version | Licence | Source |
|---|---|---|---|
| FFmpeg | n7.1.1 | LGPL 2.1 or later | https://github.com/FFmpeg/FFmpeg |
| libopus (audio) | 1.5.2 | BSD-3-Clause | https://github.com/xiph/opus |
| dav1d (AV1 decoder) | 1.5.1 | BSD-2-Clause | https://code.videolan.org/videolan/dav1d |
| libvmaf (quality score, model vmaf_v0.6.1 built in) | v3.0.0 | BSD-2-Clause-Patent | https://github.com/Netflix/vmaf |
| AndroidX, Jetpack Compose, Media3 | see app/build.gradle.kts | Apache 2.0 | https://developer.android.com/jetpack |
| Kotlin coroutines | 1.10.1 | Apache 2.0 | https://github.com/Kotlin/kotlinx.coroutines |

Since 2.0 every video is encoded by the phone's own encoder chip (HEVC, AV1 or H.264) through Android and Media3; the
phone maker licenses it. The app ships no video encoder of its own. FFmpeg makes the sound, joins pieces and measures
quality.

Icons are drawn in code (stroke paths) for this app.
