# MeConverter plan and status

Package `com.goonightza.meconverter` · minSdk 29 (Android 10) · target/compile 36 · Kotlin + Compose · arm64 only.
Main test phone: OnePlus 10T (Snapdragon 8+ Gen 1: no AV1 hardware decoder, so AV1 plays through Android's software decoder).
Mockups: https://claude.ai/artifact/WEvvKVHkB1fZ6RXVPJyWpa

## Build
- push to main = check build (GitHub's machines; the repo is public, so minutes are free).
- commit message starting with `release` = GitHub release with the APK and a direct download link.
- `[test]` in the commit message (or Run workflow) = emulator test: real conversions, service, every screen. Report and
  screenshots go to the `smoke` branch; build logs to the `ci-log` branch.
- FFmpeg is built by `.github/scripts/build_ffmpeg.sh` (FFmpeg n7.1.1 LGPL + SVT-AV1 2.3.0 + Opus 1.5.2 + dav1d 1.5.1 +
  libvmaf 3.0.0) and cached; it is rebuilt only when the script changes.
- Signing: set secrets KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD before the 2nd release.
  Without them the APK is signed with a temporary key and later versions cannot install over it.

## How it works
- FFmpeg is a separate program (`libffmpeg.so`), run as a child process: a crash in it never takes the app down.
- Scan: Android's video list only (no file opened) → candidates, skipped (already small), converted, duplicates
  (same size + length, then the same fingerprint). Biggest saving first.
- Per video: Probe (Android's media reader) → Analyse (frames: motion, camera shake, noise, flat areas, real detail,
  black bars) → Plan (resolution ≤ setting, 30 fps unless fast motion, crop, deshake, denoise / AV1 film grain, audio)
  → Tune (encode 2–3 pieces of the hardest scenes, VMAF against the source, search the largest CRF that meets the
  target; the start CRF comes from what worked for similar videos on this phone) → Encode (SVT-AV1 10-bit, preset 6
  auto / 3 smallest) → Verify (opens, same length, sound kept, this phone has decoders for it) → Save.
- Fallbacks: AV1 encode fails → plain settings → phone's HEVC chip. Phone can't decode AV1 → HEVC, remembered.
  Phone can't read Opus in MP4 → sound re-encoded as AAC, remembered.
- Never converted twice: fingerprint = size + SHA-1 of first and last 64 KB, stored for sources and outputs.
- Queue: foreground service, started from the screen only. Waits for the charger (setting, smallest mode, night pass),
  rests when the phone is hot, puts an interrupted file back in the queue. Android 15+ allows about 6 h a day of this
  work: then it stops and continues next start.
- Night pass (setting, off by default): while charging, redoes converted files from their original at the smallest
  setting and keeps the result only if it is smaller. Originals of files waiting for it are not offered for trash.
- Originals are never deleted by the app: History offers Android's own "move to trash" (restorable for 30 days).

## Emulator test (API 34, ARM code through translation), 20/12/2026: ALL PASS
- 960×540 30 fps H.264 4.8 MB → AV1 451 KB, VMAF 93.0 (CRF 48 found in 5 tries).
- 1280×720 60 fps shaky + noisy 9.4 MB → AV1 30 fps, stabilised, 349 KB, VMAF 93.1 (CRF 54).
- Already-small file skipped (BPP 0.019); same content under another name skipped (fingerprint); duplicate set found;
  fast mode (HEVC chip) through the queue service: 1.6 MB → 435 KB; every screen opened.

## Done in 1.0 (emulator-tested; not yet tested on a real phone)
Home (scan, saving estimate, mode, biggest wins, pick a video), AI analysis screen (switches with per-switch savings,
real VMAF test), queue, history + before/after compare, settings (night pass, charging only, save location incl.
SD card, quality target, max resolution, language), duplicates, diagnostics (copy report).

## Not in 1.0
- Different CRF per scene inside one video (1.0 tunes one CRF per video on its hardest scenes).
- Removing duplicate frames (FFmpeg's mpdecimate is GPL-only).
- HDR10 mastering metadata and Dolby Vision are not carried over (HDR transfer and colours are).
- AV2 (no phone can play it yet).

## Working rule (owner)
- When a diagnostics report or problem comes in: only collect and list the defects (cause, impact, proposed fix).
- Do not change code, push or release until the owner gives the command to fix. Then fix everything in one release.

## Defect list
(empty)
