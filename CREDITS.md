# Credits and licences

MeConverter's own code: © goonightza-coder.

The app runs the FFmpeg program as a separate process (`libffmpeg.so` in the APK). It is built from unmodified
sources by `.github/scripts/build_ffmpeg.sh`, which names the exact versions and options, so anyone can rebuild or
replace it. The build is LGPL-only: no `--enable-gpl`, no x264, x265, vidstab or other GPL parts.

| Part | Version | Licence | Source |
|---|---|---|---|
| FFmpeg | n7.1.1 | LGPL 2.1 or later | https://github.com/FFmpeg/FFmpeg |
| SVT-AV1 (AV1 encoder) | v2.3.0 | BSD-3-Clause-Clear + AOMedia patent licence | https://gitlab.com/AOMediaCodec/SVT-AV1 |
| libopus (audio) | 1.5.2 | BSD-3-Clause | https://github.com/xiph/opus |
| dav1d (AV1 decoder) | 1.5.1 | BSD-2-Clause | https://code.videolan.org/videolan/dav1d |
| libvmaf (quality score, model vmaf_v0.6.1 built in) | v3.0.0 | BSD-2-Clause-Patent | https://github.com/Netflix/vmaf |
| AndroidX, Jetpack Compose, Media3 | see app/build.gradle.kts | Apache 2.0 | https://developer.android.com/jetpack |
| Kotlin coroutines | 1.10.1 | Apache 2.0 | https://github.com/Kotlin/kotlinx.coroutines |

Fast mode uses the phone's own HEVC encoder through Android (the phone maker licenses it); the app ships no HEVC encoder.

Icons are drawn in code (stroke paths) for this app.
