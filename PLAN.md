# MeConverter plan and status

Package `com.goonightza.meconverter` · minSdk 29 (Android 10) · target/compile 36 · Kotlin + Compose · arm64 only.
Main test phone: OnePlus 10T (Snapdragon 8+ Gen 1: hardware HEVC encoder, no AV1 encoder).
Mockups: https://claude.ai/artifact/WEvvKVHkB1fZ6RXVPJyWpa

## Build
- push to main = check build (GitHub's machines; the repo is public, so minutes are free).
- `[test:pieces,replace]` = quick check + only those sections of the full test (convert, pieces, quality, replace,
  service), for rounds during a fix; the last round before a release runs everything with `[test]`.
- commit message starting with `release` = GitHub release with the APK and a direct download link; `release … [test]`
  = the same, but only after the full emulator test passed (the usual way to release).
- `[test]` in the commit message (or Run workflow) = emulator test in two tiers: `SmokeTest#quick` (FFmpeg, one real
  conversion with quality measuring, screens) first; `SmokeTest#full` only if quick passes. Report and screenshots go
  to the `smoke` branch; build logs to the `ci-log` branch.
- FFmpeg is built by `.github/scripts/build_ffmpeg.sh` (FFmpeg n7.1.1 LGPL + Opus 1.5.2 + dav1d 1.5.1 + libvmaf 3.0.0)
  and cached; it is rebuilt only when the script changes.
- Signing: secrets KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD are set (21/12/2026, from 2.3). Up to
  2.2 the APK was signed with a temporary key; 2.3 needs one last uninstall, after that every version installs over.

## 2.0: fast mode only
The phone should not work for a long time on one file, so 2.0 keeps only the fast way: the phone's own encoder chip.
AV1 on the CPU (auto / smallest modes), the night pass and the test-before-encode step are gone. Rule for every
change: never slower, only faster or smaller.

How a file is made:
1. Skip check from the file's own numbers (no frame opened): too short, already small, already HEVC/AV1 at a low bitrate.
2. Quick look (frames at keyframes only): motion, noise, flat areas, real detail, black bars. For the next file this
   runs on the CPU while the chip encodes the current one.
3. Plan: resolution ≤ setting (480/720/1080/1440/keep) and lower when the picture holds less detail; 30 fps unless fast
   motion; bars cut; bitrate = model (kind of video × resolution × quality target) × the learned factor; optional size
   limit (bitrate fitted to the size, resolution lowered if each pixel would get too few bits).
4. Encode with Media3: decoder chip → GPU (drop frames, crop, resize, noise filter in one pass) → encoder chip. Decoder
   and encoder run at full speed (operating rate / priority). The app's own encoder settings: B-frames, keyframe every
   10 s, real output frame rate; if the chip refuses them, Media3's settings; if a codec fails, the next one
   (AV1 chip → HEVC chip → H.264 chip). What fails once is remembered.
5. Videos over 90 s are made in pieces of about 1 minute, each with its own bitrate from the motion in it (same total).
   Pause stops the piece being made (it is made again on resume); finished pieces stay, also after the app is killed.
6. Sound by FFmpeg on the CPU at the same time as the picture: Opus (AAC if the phone cannot read Opus in MP4, original
   if already small).
7. Join without re-encoding; only the date and place of the original are kept. Pieces whose encoder set-up data differ
   go through MPEG-TS so each keeps its own.
8. Check: opens on this phone, same length, sound kept, a frame decodes. Save, read back.
9. Quality (VMAF on a few 2-second pieces) measured by the CPU while the chip works on the next file. The learned
   factor for that kind of video moves toward the target. History shows the score for every file. The original goes to
   the trash (setting) only after this, and never when the score is clearly under the target.

Speed choices measured on the phone:
- Two files at once: after a few files one at a time, a few in pairs; kept only if pairs are 15 % faster in total.
- GPU noise filter: turned off by itself if files with it convert >12 % slower per pixel.

Other:
- No charger needed. Settings: only while charging (off), rest below 20 % / 10 % / never, "Convert now" button while
  waiting. A very hot phone always rests.
- Convert and share: share a video to MeConverter → converted first in the queue → share sheet opens (or a
  notification when the app is in the background). Largest file setting for it (no limit / 10 / 25 / 50 MB).
- New videos since last time: Home asks "convert them now?".
- HDR kept by default (if the chip cannot, made normal and remembered); setting to always make it normal.

## Emulator test (API 34, 21/12/2026): quick 30 s + full 5 min, ALL PASS
The emulator has no video chip: its software HEVC encoder (max 512×512) stands in, so sizes and speeds here say nothing
about a real phone; what is tested is that every step works.
- FFmpeg runs (Opus, libvmaf); encoders listed; a 960×540 clip converted, date kept, quality measured, learning updated.
- 60 fps noisy clip → 30 fps with the GPU noise filter; small file skipped without opening frames; same content under
  another name skipped; duplicates found; portrait stays portrait.
- Size limit 150 KB → 100 KB (the emulator's encoder cannot go below a floor, so the picture was made smaller).
- 20 s clip in 4 pieces: 600 of 600 frames, pieces start at exactly 5 / 10 / 15 s; pause stops the work and redoes only
  the current piece; a killed run resumes without redoing finished pieces, full length.
- App's own encoder settings vs Media3's on the same clip: 484 KB VMAF 89.9 vs 457 KB VMAF 86.3.
- Queue service, 5 files: all done, quality measured for each, originals to the trash only after that, restored from
  History; convert-and-share opens the share sheet; new video offered on Home; another app's video converted with the
  app in the background and its original trashed when the app opened.
- Two at once on the emulator: one 3.4 vs two 3.1 Mpx/s together → stays at one (decided per phone).
- HDR: the emulator's GPU cannot read 10-bit HDR frames, so HDR files fail cleanly there. Not tested on a real phone.

Not yet tested on a real phone (OnePlus 10T): real speed, B-frames on the Qualcomm encoder, HDR, two at once, the
learned bitrate, place (location) kept.

## 2.1 (from the OnePlus 10T report of 21/12/2026 and the owner's requests)
1. The phone's battery saver killed a run ("o-kill"): the app asks once to be left out of battery saving, Settings shows
   the state and the OnePlus/OPPO "Allow background activity" page; a killed run carries on by itself when the app opens.
2. A file left "running" by a killed run goes back into the queue at app start; Queue shows a Resume card for any
   unfinished work (not only after 7 days).
3. Analysis: at most 6 samples, two readers at once, one detail frame no bigger than 1080p (emulator 374 ms average).
4. Opus at compression level 6; the report shows the sound's speed and how long a file waited for it.
5. Small pictures: big reductions are made in halves on the GPU (2.0 skipped source pixels: shimmer, VMAF 85 at 480p),
   more starting bits for small pictures, learning per size class (480/720/1080/bigger), first 3 files move fully.
6. Report: real speed of the last 5 files (× real time, encode, waits), sound speed, background permission.
7. Settings chips wrap to a new line (the "Keep" chip was squeezed on the 10T).
8. Full-screen before/after player: both videos play in step, split line, pinch zoom (double tap resets), seek bar,
   one-frame steps, turns with the phone.
9. Picture only: per video (analysis screen) or for every file (Settings); originals of such files are never deleted.
Emulator test 21/12/2026: quick + full ALL PASS (adds: picture-only, full-screen player plays and steps, chips).
Not yet tested on the OnePlus 10T: all of the above.

## 2.2
- "The original when done": keep / move to the trash / replace (delete for good). Replace: the new file is saved next
  to the original (name_mc.mp4); after every check and the quality measuring, the original is deleted for good and the
  new file takes its name (.mp4). A confirm step when turning it on. Never for picture-only files or files below the
  quality target. Files the app may delete go at once; other apps' files from the open app (no dialog with Media
  management), like the trash. History shows "replaced"; no restore, no full-screen compare for those.
- Test: the full test has sections (convert, pieces, quality, replace, service); `[test:replace]` in a commit message
  runs the quick check + those sections only (1.4 min on the emulator instead of 6). The last round before a release
  always runs everything. The emulator is saved after its first start and reused (cache).
Not yet tested on the OnePlus 10T: replacing originals that belong to the camera app.

## 2.4 (from the OnePlus 10T report of 21/12/2026: 12.4–12.7× real time at 480p; VMAF 74 and 85)
- Measuring: the original is scaled with plain bilinear for comparing, the closest to the GPU (emulator, near-perfect
  file: bilinear 99.9, bicubic 96.8 as in 2.0–2.3); VMAF with Netflix's phone model (these videos are watched on
  phones). Learning starts fresh (2.3's values were pushed up by the measuring) and moves at most +20 % / −25 % a file.
- Own encoder settings: QP no finer than 18 (fewer bits on easy, still scenes).
- Long videos: two pieces at once on two encoder sessions when this phone does that 15 % faster (measured once:
  2 pieces alone, then 2 together). Emulator: 1.4× vs 1.5× → stays at one; every frame kept with two at once.
- Report: each file's sizes, real bitrate and the bitrate asked; the last 5 quality results with their pieces.

## 2.5 (from the 2.4 report: two pieces at once 11.5× → 14.3×, 737 → 126 MB; quality 83.9 at the start, 99+ elsewhere)
- Own encoder settings: QP ceilings too (frames ≤ 40, keyframes ≤ 34), so a new encoder session can't start coarse.
- Quality: long videos are also measured at the start of a middle piece; learning uses the average of the parts,
  History and the keep-the-original rule use the lowest.
- Report: "resumed pieces" counts only pieces from an earlier run.
- CI: `release … [test]` releases only if the emulator test passes (one round instead of two); the VMAF calibration
  keeps 2 of its 7 ways.

## Not done (and why)
- CQ (constant quality) encoder mode: Media3 offers only VBR/CBR, and VBR keeps the size predictable for the learning
  and the size limit.
- HDR quality is not measured (VMAF is for normal video).
- Removing duplicate frames (FFmpeg's mpdecimate is GPL-only).
- HDR10 mastering metadata and Dolby Vision are not carried over.

## Working rule (owner)
- When a diagnostics report or problem comes in: only collect and list the defects (cause, impact, proposed fix).
- Do not change code, push or release until the owner gives the command to fix. Then fix everything in one release.

## Defect list
(empty)

## 2.6
- Every piece's length is checked as soon as it is made (OnePlus 10T, 2.5: one file came out 108 s longer than the
  original and failed only at the very end). A wrong piece counts as a failure of the encoder settings: the file is made
  the next way (own settings → Media3's), and the phone remembers it. Notes: piece.length, verify.dur now shows picture and sound lengths.
- Quick analysis is capped at 8 s (one file took ~35 s); slow files leave an analyze.slow note (size, fps, codec, keyframe spacing).

## 2.7
- The 2.5/2.6 failure was the original, not the encoder: a file cut short by an editing app kept 108 s of cut-off frames.
  Pieces now count only frames inside the length the original plays; a piece whose part of the original is itself the
  wrong length is cut again by time and made again with the same settings (only a piece that is wrong although its part
  was right blames the encoder). 2.6's wrong "own settings off" is undone once (fix27). Notes: source.beyond_end, source.keyframes.
- Analysis: hard 8 s limit (readers run outside, never waited for); if Android's reader has under 2 frames after 4 s,
  FFmpeg reads keyframes only (brightness and black bars). analyze.slow shows the first-frame time.
- Two pieces at once: any gain over 5% counts; measured once per phone (lanes2), not again each version.

## 2.8
- Analysis: FFmpeg runs stop at once when given up (they used to run to the end: 2.7's 8 s limit took 15 s); the FFmpeg
  fallback jumps to each point and decodes one keyframe there (starts after 2.5 s without frames from Android's reader).
- VMAF: a spot still low after the ±1 frame check is measured again with frames paired by time; one spot far below all
  the others is left out of the learning (still shown as the lowest). Notes: vmaf.odd.
- Learning comes down faster when far above the target (−40 % per file, three quarters of the way).
- Long videos: the first piece's VMAF is measured while the chip makes the next pieces; pieces not started yet get the
  bits for the target (×0.7–1.15). Never waited for. Notes: infile.
- Calm videos: still screen recordings at half the frame rate, calm talks at 24 fps (only from measured motion).
- Sound: two identical channels → one channel at half the bits; talks coded as speech (Opus voip).
- VMAF skipped for 3 of 4 files when the learning is settled and originals are kept.
- speed.files shows the source (codec, fps, kbps), 1 or 2 pieces at once, fastest and slowest piece.
- History: long-press to select and remove, clear all (rows hidden, fingerprints and totals kept). DB v4 (hidden).
- New videos by themselves (setting): JobScheduler content trigger → queue → converter (notification if Android refuses).
- Biggest saving first: already the queue order (prio = MB saved).

## 2.9
- Queue: long-press to select waiting files (taken out of the queue) and recent entries (taken out of the list), clear
  the queue at any time (the running file is not affected), all waiting files shown, "cancel this file" on a running card.
- Compare player: no help text under the buttons.
- Report: counters and timings start again with each version; notes and crash reports of this and the previous version only.
  speed.files "asked" is after the in-file change.
- Quality all through long videos: every third piece measured (not only the first), down to half the bits when 4+ above target.
- Still screens: pieces whose stored frames are tiny (repeats) get 10 or 5 fps and fewer bits (screen recordings only).
- 720p videos with little real detail are made smaller too (504/480p). Opus stereo 32 kbps (was 48).
- Three pieces at once: tried once per phone, kept if 5 % faster (lanes3).
- Videos of 12+ minutes in 2-minute pieces.
- Keyframe spacing test (10 s vs 20 s), once per phone, only when the queue is empty (Experiment, gopS).

## 3.0
- In-file control decides from the weakest spot of the measured piece, at most −30 % per step (2.9: a later part fell to 74.7).
- Learning uses the average but never more than 6 above the weakest spot. Lower floor 0.15 (was 0.3).
- QP ceiling follows the bits: +2 under 0.05 bits/pixel, +4 under 0.035 (2.9: 480p asked 363 kbps, made 439).

## 3.1
- A spot 15+ below all the others (others 85+) is shown as the lowest but not learned from, nor used by the in-file
  control (3.0: 74.6 at one spot, 98–100 elsewhere, hard to tell apart by eye; 720p bits had gone up 19 %).
  vmaf.odd_detail: per-frame scores, frame counts, the same part 1 s later, noise filter, fps, sizes.
- One-time: 720p general k back to 0.37 (fix31).

## 3.2
- Softening (tent filter) before a resize that is not a clean half (e.g. 1080 → 720); vmaf.odd_detail adds a score against
  a GPU-like resize of the original.
- Experiment also tests 3 B-frames vs 2 (once, queue empty; kept only if clearly better and the chip took it).
- Learning counts as settled after 3 files; then 1 file in 5 measured. In-file control always on for long videos.
- The 3 biggest candidates are analysed when the library is scanned (convert starts at once).
- Home: "get space back now" card (originals of checked, measured, not-muted files to the trash).
- Settings: quality choices say how much bigger/smaller.
- A size limit (sharing): constant bitrate and no QP bounds, so the limit can be met (emulator: 208 KB for 150 KB).

## 3.3
- Downloaded .mp4 files in fragments (Probe.fragmented: a moof box among the top-level boxes): the analysis reads them
  with FFmpeg only (Android's readers had to walk the file: 8 minutes for a 2-hour download in 3.2). Keyframe lookup for
  other files is capped at 2 s. Files that once took over 9 s are not analysed ahead at start again (slowAna).
- Pieces: bounds found in the one pass over the file that counts frames (first keyframe at/after each share), no jumps.
- Softening resize done at the new size (4 reads per new pixel) instead of a full-size pass (3.2's file was slower).
- speed.files shows "in fragments" and "softened resize".

## 3.4
- A .mp4 in fragments whose length Android reads as under 3 s gets its length from FFmpeg (emulator test: a fragmented copy was skipped as too short).

## 3.5
- One file at a time (the user's choice): two files at once is gone (it took a long video's two pieces at once away).
- Clips of 40–90 s are made in two halves, two at once.
- Long videos: when a measured piece is 4+ above the target and the chip made 15 %+ more than asked, the QP ceiling goes
  up 2 steps for the pieces to come (up to 6, hardware chips only); back down when a piece comes close to the target.
- Experiment: encoder priority realtime (0) vs as fast as possible (1), timed A B A B, once, queue empty.
- "softened resize" in the speed note is per file.

## 3.6
- History's "move originals to trash" leaves out picture-only files (their sound is only in the original) and low-quality ones.
- Work is dropped only when a file really finished or failed, never while it is being stopped.
- Home: "delete for good" the originals this app trashed (Android asks first), so space comes back during a whole-phone run.
- QP ceiling raise judges itself over 6+ pieces each way (made/asked) and is turned off for good on a chip with its own floor.
- Between files, a warm phone (thermal LIGHT+) gets up to 60 s to cool down when something is waiting.
- Scan: .mp4 files in fragments listed with no length get it from FFmpeg (once per file).
- Report: pieces.last (asked→made kbps, ceiling steps), heat at start→end, notes up to 1200 chars, last 3 files.

## 3.7
- Green flashes now and then in another player (OnePlus 10T, a 2 h 20 min file): every new file is decoded for real
  around every join and a few keyframes (FFmpeg, two at a time). A fault: joined again through MPEG-TS (each piece carries
  its codec set-up), learned (joinTs); still faulty: made again with Media3's settings, learned (tunedOk off); still faulty:
  not saved. The encoder repeats the codec set-up at every keyframe (KEY_PREPEND_HEADER_TO_SYNC_FRAMES; dropped once if refused).
- Settings: "Check converted files" decodes earlier long files around every minute; faulty ones are deleted and their
  originals queued again (where the original is still in place).
- "When done" (4 choices) in Settings and per file on the analysis screen: keep both in the MeConverter folder / a chosen
  folder; replace the original (to the trash / deleted for good). Replace puts the new file next to the original and it
  takes the original's name once the original is gone. Picture-only files never replace. Over v2 has a 5th field (dest).

## 3.8
- Converting a video again (to test, or after a change): the queue shows "Convert again" on entries skipped as converted
  before; the analysis screen says a video was converted before and converting it there makes it again. History's remove
  asks: hide (the app still remembers) or remove and forget (the video goes back to the list to convert).
  Forgetting keeps the row and its out_fp (the app's own files stay known) and puts "old:" before its fingerprint.
- Home: files from an earlier run of a video converted again are offered for deletion (Android asks); totals stop counting them.

## 3.9
- Home: "Videos on this phone" with New / Done / All on one row and a sort menu (biggest saving, largest, newest,
  oldest, longest; remembered). Done rows show size before → after and VMAF, open the comparison, and have "Convert again".
- Analysis: quality target per file (High 95 / Balanced 93 / Saver 90, each with its estimated size). Over v2 field 6 (q);
  the plan, the in-file control, learning (k is independent of the target factor) and the low-quality guard use the
  file's target; a file with its own target is always measured.
- Removing entries (History, the queue's recent list): hide, forget, or delete on the phone too: the new file / the
  original / both, to the trash or for good (Android asks). Originals that are the only full copy are kept; deleting
  the last copy of a video is said plainly. A new file deleted with its original kept: the video can be converted again.

## 3.10
- Queue: a file queued while the last file's quality was still being measured waited for it, then the loop ended and the
  file sat in the queue. Now it starts at once (the measuring goes on beside it) and the loop looks at the queue again
  before it stops. The cool-down between files (warm phone, up to a minute) is shown, with "Convert now".
- Without sound, a replace chosen for a file (analysis screen) is allowed after a plain warning; Settings' replace still
  keeps a picture-only file's original. The delete dialog can delete a picture-only file's original, with the same warning.
- Analysis: resolution per file (480p–1440p / keep, never above the original, each with its estimated size; Over field 7);
  the "lower resolution" switch and the "largest file" card are gone (share still uses Settings' size).

## 3.11
- 3.10 report (OnePlus 10T, 2 h 20 min file): part 64 read VMAF 1.0 (lowest 0.0) against its original, decoded without
  an error, and the bits of the rest were changed by it: very likely the green flashes. Every piece is now checked as
  it is made (CPU, beside the chip): its first 1.5 s decoded in full and its keyframes, for decoder faults and green
  frames (both colour channels near zero, signalstats). A piece measured under VMAF 30 counts too and changes no bits.
  Faulty pieces are made again (twice at most), then the whole picture with Media3's settings, then the file fails.
- The join check took 394 s (10 s a place: each started 1 s before the join and so decoded from the keyframe 10 s
  earlier). Now from the join's own keyframe, joins only, 4 at a time, green frames counted too.
- "Check converted files" also scans every keyframe for green frames.
- Two pieces at once: an encoder released while in use (3.8) is counted; after 3 such failures one at a time.

## 3.12
- 3.11 on the OnePlus 10T: all 70 pieces of the 2 h file flagged ("PPS changed between slices", from the codec set-up
  repeated at every keyframe since 3.7) and made again; each check took 69 s (the 1.5 s limit was an output limit, and
  the green filter passes no normal frame, so the whole piece was decoded), the CPU was full, pieces took twice as long
  and Media3's muxer gave up on a lane (no sample for 10 s). The file never finished.
- The set-up is no longer repeated (MP4 has it in the header). The window limit is on the input. Two checks at a time.
  A decoder message in more than a third of the pieces is the check's: no piece is made again for it (noted; the join
  check of the whole file decides). Green frames and VMAF < 30 still make a piece again. The lanes failure count is reset.

## 3.13
- 3.12 on the OnePlus 10T: the 2 h file still flashed green. Every piece measured on the first pass (made two at once)
  read VMAF < 30; made again one at a time they read 88–98. Green flashes only ever came in long videos, the only ones
  made two at once. Two at once is now off (Prefs lanesOn; tests turn it on to keep its trial tested): ~20–25 % slower.
- Pieces: every frame decoded small (no deblocking) and its U/V averages compared with the 8 frames before and frames
  4–12 after; far below both (towards green) = a flash; both near zero = always. The same flashes at the same frames after
  a re-make = the video itself. Flashes in more than a third of the pieces on the first pass = the detector misreads
  this video (noted, nothing made again). Keyframe-only checks count green frames only (their decoder messages came
  from the skipping: many slices a picture).
- A piece read under VMAF 30 is measured once more before it counts as broken; the whole file is then always measured.
- Bits per piece from the original's bytes in each piece when the analysis has no samples (3.12: all 531 kbps).
- "Check converted files": every frame of every file for flashes; times noted (recheck.found).

## 3.14
- 3.13 report: "PPS changed between slices" in 70/70 pieces whether made two at once or one at a time; a piece made
  alone still read VMAF < 30 twice. The phone's HEVC encoder makes several slices a picture and now and then puts a PPS
  between them. FFmpeg (and players built on it) drops the rest of that picture: green. Phone players do not mind.
- Nal.scan reads a file's structure (MediaExtractor samples, no decoding): pictures with a parameter set after a slice,
  and whether those sets are copies of the header's. Nal.strip takes all in-band VPS/SPS/PPS out (filter_units, stream
  copy) when every one is a copy; the result must read clean. Every new file goes through it (cleanPs); different sets
  turn Media3's own encoder settings on for the next files. In-file VMAF is measured on a stripped copy of the piece; a
  reading under 30 on a piece with such sets does not make the piece again.
- The full-frame flash check is gone from the pipeline (28.6 s a piece, hot phone). Two at once is on again.
- "Check converted files" reads every file's structure (seconds a file) in CheckService (survives a swipe), repairs
  repairable files in place (written back over the app's own file; size and fingerprint follow), the rest can be made again.
- Queue shows only the work in hand; History shows done, skipped and failed (filter chips) with Convert again / Try again.

## 3.15
- 3.14 on the OnePlus 10T: the 2 h file did not flash (11.7x, 610.6 MB, VMAF avg 93.5 / low 89.9) and read clean, but
  "Check converted files" also read the flashing 3.12 file clean: the parameter-set theory did not explain it. The
  likeliest change: 3.12 gave every piece the same bits (analysis without samples) and the chip overshot to 1441 kbps in
  busy parts, with 8 odd VMAF readings; 3.14 shares bits by the original's bytes. Not proven.
- The check card is gone (it said "no faulty files" for files that flash). Old long files: Home › Done › Convert again.
- The joined file is not read again when every piece read clean (29 s on 2 h); cleanPs still runs otherwise.

## 3.16
- 3.15 report: a 2 h 1 min file (frames past its end: trimmed by an app without making it again) read VMAF 0.0 and 3.3
  in places while piece starts read 97.7: picture off its original (and off its sound) in places. Likely: Android's
  reading and FFmpeg's count time differently in a file with a hidden start (edit list), so the cuts landed seconds away.
  It was saved as done; the original stayed (low quality keeps originals). Learning took it in and k went 0.22 → 0.25:
  the next 2 h file came out 709.5 MB instead of 610.6 MB.
- Before any piece is made: one-frame cuts at three bounds, the first frame's size compared with Android's (no decoding).
  Different = no pieces, one pass. After measuring: a place under VMAF 30 = not learned from; the new file is deleted and
  the video made again in one pass once (original kept meanwhile); still under 30 = kept with a warning in History.
- k3_general_720 back to 0.22 (met the target in 3.14). Test: lt.mp4 (l.mp4 trimmed with -ss 2.9 -c copy) in pieces,
  VMAF against its original.
- From here: no new features; fixes from reports only.

## 3.17
- Compare player: dragging the time bar paused both players and nothing played them again; now it plays on from the new
  place when it was playing before (frame steps still pause).
- In-file control: halfway between a piece's average and its weakest spot, at most ±15 % a step; a weakest spot more
  than 5 below the target still decides alone (up to +30 %). 3.14/3.16: the same 2 h file came out 610.6 / 702.5 MB.

## 3.18
- 3.17 report: part 43 read VMAF < 30 twice and 98.1 once made again: the chip does make a broken piece now and then
  (likely the green flashes all along), and only one piece in three was measured. Every other piece is now compared with
  its own part of the original at a few moments (each at a keyframe of the piece; 160×90; PSNR); under 18 dB = made
  again. More than a third on the first pass = the check (noted). Off when the picture is cropped, has fewer frames or
  is HDR made SDR.
- Crash "Index 3, size 3" (R8 map now kept on the ci-log branch: LazyList measuring): lists written from a background
  thread while drawn. History, Queue and the library scan now hand them over on the main thread.
- Deleting new files: the app deletes (or trashes) its own files itself; Android's "Deleting videos…" window hung.
  Originals still go through Android.
- An original with frames past its end is always measured as a whole (3.16's safety net had been skipped as "settled").

## 3.19
- 3.18 on the OnePlus 10T: 9.3x instead of 11.6x (four-moment check: 12 s a piece; encode and VMAF slowed by the load);
  five pieces at 16–18 dB made again needlessly; part 10 truly broken (VMAF < 30 twice, 97.7 once made again).
- The picture check is one frame a piece (middle keyframe, one thread). Under 18 dB it is confirmed with VMAF first;
  only VMAF < 30 makes a piece again. It watches its own cost: over 1.5 s a piece over the first five = off for the file
  (twice in a row = off on this phone); a warm phone skips it.
- Two at once: broken parts counted across files; more than 1 in 20 over 140+ parts = one at a time from then on.
- What the app decided for a file is kept in plain words and shown in History ("AI · …"): repaired parts and their
  minutes, one pass for a trimmed original, standard settings after repeated faults, checks reduced for heat or speed.

## 3.20
- Checks: each optional check (join decode, picture, structure) earns its place on this phone. After every file it is
  told what it cost and what it found; ten files in a row with nothing found while costing over 1 % of the file's time
  = off, reason kept in plain words. Back on by itself when a problem of its kind shows up another way (VMAF finds a
  broken piece → picture check; a whole file off its original → join and picture checks). The whole-file quality
  before an original is touched is not in there.
- Background measuring of earlier files waits while the current file joins/checks/saves and while the phone is warm
  (at most 10 min); 3.19's third back-to-back run: join check 65 s instead of ~12 s.
- Settings: "What the AI decided on this phone" (checks, two at once, chip settings) and "Start these decisions over".

## 3.21
- 3.20 on the OnePlus 10T: the same 2 h file 575.7 / 620.9 / 638.8 MB; the third run hit thermal 3 and waited.
- In-file control: the piece's average decides (the weakest spot alone only when > 5 below the target).
- The whole file is measured for the next 3 files (verifyLeft) so the learning confirms the smaller sizes keep the target.
- Heat: warm (LIGHT) = no in-file measuring; hot (MODERATE) = the second lane waits until it cools (one at a time)
  instead of the whole queue stopping. Noted in plain words.
- The app's own size tests (Experiment, idle only, cool phone, queue empty): QP floor +4 and QP ceiling +2 tried on a real
  part of three different long videos, made twice at the same bits; score = VMAF gained + 4 per halving of size; kept
  when the mean is > 0.3 better. Shown in "What the AI decided". Piece length and measuring frequency are not A/B
  tested (no fair comparison within a file); heat decides the measuring instead.

## 3.22
- 3.21 report (11:53): 2 h file 524.4 MB at 9.8x on a warm phone; its quality was still waiting for a cool phone
  (vmaf.bg_waited 1, nothing measured). The swipe at 11:21 in that report was before 3.21 was installed, not the cause.
- A file whose quality is still to be measured stays on the Queue screen ("Quality check": waiting to cool / checking n %)
  and goes to History when it is done. The converter's notification says so too. Stats in the report: measuring=n.
- MeasureJob (JobScheduler, persisted, battery not low): measures what is left when the converter is gone (swiped away,
  closed by the phone, restarted), without a foreground service. Warm: looks again every 10 min, after 6 looks measured
  anyway. One file at a time whoever asks (mutex). RECEIVE_BOOT_COMPLETED added (needed for persisted jobs).
- The measuring list entry goes only after the result is saved; rows left "being measured" by the old order are freed at start.
- Opening the app with a queue the user stopped no longer starts that queue just because a measurement was left.

## 3.23
- 3.22 report: 2 h file 499.0 MB at 11.2x, VMAF 92.2 / 88.2; only 2 of 70 pieces measured in the file (warm), and one easy
  first piece had set the rest to x0.85.
- Quality target is a number, 85–97 (Settings, and per file); standard 92 (93 before; a hand-picked 90/95 stays).
  Planner.qf is continuous.
- Scene: bits shared between the pieces by how busy each is (the original's bytes in it, or the analysis motion), with an
  exponent learned from the pieces measured in each file (starts at 0.5 = the old square root). Same total.
- In-file control waits for three measured pieces, then the geometric mean of the last four (exception: a piece more than
  6 below the target raises the rest at once).
- The picture check left the conversion. After converting, when nothing is being converted and the phone is cool, one
  frame of every piece not measured yet (one core, qa row keeps how far it came: plan|starts|seen|vmaf). Under 18 dB:
  confirmed with VMAF, then the video is made again (first as before, next time in one pass, then kept with a warning).
  The converter stays up at most 10 min for a warm phone, MeasureJob carries on. A file is in History when all is done.
- Screens: Home (pick several, "all" asks first, one row for the space that can be freed -> SpaceScreen), before
  converting (button always in sight, AI's choices folded), Queue (one card, next/remove per file), History (by day,
  pictures, quality tag, original's state, share/remove several), compare (keep both / replace / delete the original, to
  the trash or for good; save a copy to), player (plays by itself, hold for the original, places worth a look, ±10 s,
  sound switch), Settings (four groups). Gone: "convert and share" button, share size limit, "converted before" card.

## 3.24
- 3.23 on the OnePlus 10T: 534.5 MB at 11.9x, piece 14 of 70 broken (13.9 dB, VMAF 0; made/asked 1.71, 1.25 elsewhere;
  piece 13, made at the same time, broken too and repaired in time) -> the whole video was made again (14 min), 571.3 MB
  at 9.9x (join check 64 s). Quality 92.2 / 92.4 / 92.7 at 499 / 534 / 571 MB: three of the four places measured did not
  answer to the bits (two lay 3 s apart), so the learning kept adding.
- Runs: every measured run of a video is remembered (content fingerprint, last 5). Made again it starts from the smallest
  run that reached the target (1 below is enough), more bits without gain are taken back, stuck places are left out of the
  average. A video made before no longer moves the bits of other videos.
- Learn: once a kind is known, −1.2…+2 around the target changes nothing. fix324: 720p factor back to 0.18 once.
- Quality.spots: whole files at evenly spread places (4 next to a conversion, 8 when idle and cool); pieces measured while
  converting count in the file's average and lowest score.
- Odd: before joining, pieces of an odd size (made/asked > 1.22 × the middle), made at the same time as a faulty one, or
  just made again are looked at (one frame, VMAF confirms).
- Repair: a faulty piece found after converting is made again alone: good stretches copied out of the finished file, the
  piece encoded from the original, joined, checked (frames, sound, length, picture in place), saved, then the old file
  goes. Twice at most, or more than n/6 pieces: the whole video as before.
- The join check moved to the check after converting (1.5 s decoded after each join); files that cannot be looked at
  afterwards (HDR, no path) keep it while converting. Only joins faulty: joined again through MPEG-TS.
- Slow stretches: noted with the reason the phone gives; the in-file measuring rests meanwhile. Storage warning up front.
- Screens: sound saving in %, resolution boxes with the size / "original" under the number, sort menu as a popup behind an
  icon, no "more options", pictures on Home play the video, time for everything above the button, phone warmth in Queue.

## 3.25
- 3.24 on the OnePlus 10T: 508.1 MB at 10.2x, VMAF 91.9 (8 places); parts 21–25 broken in a row (21–24 made again before
  joining, 25 repaired alone afterwards in 78 s). The user had left the app or switched the screen off (probable cause,
  not proven). 3.24 remembered nothing (the entry was read before the converter had saved it: no fingerprint) and skipped
  the last look after a repair (it kept the file's name from before the rename). Both fixed; that run is seeded once.
- Care, the playbook: screen/app changes are followed; pieces made at such a moment, of an odd size, beside a faulty one,
  or made again are looked at as soon as they are done (one frame, one core, beside the chip). A faulty one is made again at
  once, one at a time until two in a row are right. What the phone was doing is counted per condition: pieces that clearly
  break more often with the screen off / in the background -> one at a time then; taken back if that does not help.
- A failing piece is made again the same way (twice) before the next way restarts the video; Fast gives up on a chip that
  stands still for a minute. A long slow stretch tries one at a time. No smaller after 8+ pieces = stopped early. A moved
  original is followed, a deleted one ends cleanly. Three crashes without progress = the file is left alone. An unknown error
  or a failed check = once more in safe mode (one at a time, standard settings, all pieces looked at). A chip setting the
  app chose itself is taken back when pieces break more often after it.
- Checks after converting wait for a hot phone only (thermal MODERATE), a warm one gets a breath between pieces.
- Test section "care": each of these made to happen.

## 3.26
- 3.25 on the OnePlus 10T: a second film (2:01:02) read VMAF 89.0 / 40.4 with places at 11 and 77; by eye the new file is a
  touch out of step with its original, the first film is not. Its part 4 had read 88+ at the same place while converting
  (against its own cut), so the picture was right and the timing was not.
- Found in the emulator with originals that have times of their own (picture later than sound, several edits): pieces were
  placed by Android's raw frame times; players, FFmpeg and the sound follow the file's edits. Clock.line reads both and
  places the pieces by the file's own time. Whether this film is that case is only known after a run on the phone.
- Not causes but results are checked now. A new file is its original in six ways: picture, timing, sound, length, colours
  and shape, playing. Each fault goes the same way: put right without converting -> that part again -> the whole once
  more another way -> kept, said so, and the original never removed by the app (warn_<id>).
  - timing: frame times of each piece against the original's (nothing decoded); Align finds where a low place belongs
    (shifts of 1/60 s up to 0.5 s, 8 s when far off) before anything is called broken; Repair.retime copies the pieces to
    their right places (seconds, no converting).
  - sound: loudness curves at three places; starts and gaps kept (aresample first_pts/async). colours: chroma of the
    pictures looked at anyway. length, shape: Complete.fault before saving.
- After a repair the same places are measured again and the score in History is the file's own.
- Once after the update: files with a score far below the target are looked at again (lookAgain); never converted again
  without being asked.
- Checks give way: next to a conversion only on a cool phone; joins are skipped once the checks took 30 s + 2.5 % of the
  video's length; the time is in the report (check.files).
- Compare: the original follows by playing up to 15 % faster or slower, no more jumps every 0.1 s.
- Left as it is: a one-pass file whose original has an edit in the middle can stay two frames off after that edit.
- Test section "match".

## 3.27
- 3.26 on the OnePlus 10T, second film: hot and slow. 11 of 16 looks while converting said faulty, 5 good pieces were made
  again, one at a time, 30 s of VMAF per look beside the chip. Clock had read every jump 167 ms (5 frames) late and the
  pieces were moved by that number alone. Reproduced: some originals make readers hold pictures back after a jump.
- Clock is only a hint now. Pieces are cut as in 3.25; where they belong is proven by finding three of them (and the
  first) in the original by their pictures before joining (prove). Reads that look bad are repeated from 1 s before.
- A look is never VMAF beside the chip: one picture, then Align. Time for looks: 15 s + 3 %, none on a hot phone. The same
  piece made again and reading the same = the check is wrong: nothing more is made again for this file, counts taken back.
- The frame-time check reads only the first two pieces (0.4 s each on the phone).
- Checks can be cancelled in the Queue (one or all); files stay, and the app then never removes that original by itself.
- fix327 undoes 3.26 once: counts against the phone, half-made files, its unfinished second look.

## 3.28
- 3.27 on the OnePlus 10T, second film: in step now (8 of 8 places), but its scores stayed at 11.2 / 88.1 / 40.4 / 93.3,
  the same as for the file that was 167 ms off: the score was wrong, not the picture. After converting it spent 260 s on
  checks and 99 s on making two good pieces again; the phone stayed hot. The user: "made is done".
- Nothing runs after a file is made: no measuring, repairs, second looks, chip tests, background job, check queue.
  Removed: MeasureJob, Experiment, Repair (kept: Look), QaState, drain/vmafStep/pictureStep, Recheck, CheckService.
- While converting: one picture of every piece (Look, ~0.9 s each, one core); a piece is made again only when its picture is
  nowhere in the original there, never for a score. Pieces measured for the size: three early, two later; learning and
  Runs come from them. Both together: 15 s + 1/60 of the film's length.
- Before saving: timing (prove), three joins, sound at three places (made again once), length, shape, colours.
- The app removes an original by itself only when every piece was seen to be right (warn_<id>).
- Quality is measured by a button in History; an original that reads oddly gives "cannot be measured", not a number.
- fix328 drops what was waiting and takes back wrong scores, warnings and remembered runs.
- Tests: four machines side by side ([test:a|b] = a and b on their own).
- Found in the tests, before release: a good clip without colour notes (other brightness numbers, same picture on screen) was
  called broken by the look and made twice. Shapes are compared when brightness differs (good 0.98, half green 0.57, another
  film 0.2). Every "broken" now writes its reason in the report.
- Not tested on the phone yet: speed, heat and size against 3.25 (second film: 610.2 s, 467.9 MB; first film: 638.9 s, 514.1 MB).
  Agreed: slower or hotter than 3.25 = the converter goes back to the 3.25 way.

## 3.29
- 3.28 on the OnePlus 10T, second film: 552.7 s (3.25: 610.2), heat 0→1 (0→2), 476.1 MB (467.9), nothing afterwards. Passed.
  Left over: 22 of 61 pieces not looked at (a look took 1.7 s, not 0.9), so its original could not be removed.
- The user wants originals to go, and chooses in the app how (trash or for good). Every way an original can go was gone through:
  every piece is looked at (measuring for the size: three pieces); "nothing could be compared" is no longer "seen right"; HDR and
  unreadable originals are kept; one rule (Originals.why) for the app's own removing, Manage space and History, which says why;
  right before a removal the new file must still be there with its full size; files without sound only after a yes (muteGone).
- How pieces are encoded did not change, except that later pieces are not measured any more (two of five).
- Found in the tests: after a piece failed, the other lane could take its old cut file just before it was deleted, and every retry
  then found no file (safe mode saved the file, slower). The cut is made again when its file is gone.
- Not tested on the phone yet: the time all 61 looks take, and Android's own removing with Media management on OxygenOS.

## 3.30
- 3.29 on the OnePlus 10T: nothing could be converted. Android refused one class of the shipped app
  (Convert$body$r$1, "failed to verify": R8 wrote a wrong register move in the conversion's one big coroutine). Every
  emulator test had passed, but on another build: the tests built the app with keep rules (-PrelTest), the release without.
- Now: the release always has the tested rules; the app and its test are built once, in the build job; every test
  machine installs those very files; the release is that same file (its SHA-256 in the notes). One machine runs on
  Android 15 (the phone's). Each machine also loads and starts every class of the app in a run of its own (SmokeTest#classes).
- Looks: at most about 4 minutes for a 2-hour film (3.29: 7).
- Not changed: how videos are made, measured and checked.
- Before release: all five machines passed on one build (Android 14 x4, Android 15 x1), every class loaded on each.

## 3.31
- 3.30 on the OnePlus 10T, second film: converted, 61 of 61 pieces seen right, but 744 s (3.25: 610), heat 0→3, 503.9 MB.
  The phone was warm at the start (the queue waited), got hot, and most pieces were made one at a time (each piece was
  faster than in 3.28: 14.6 s against 17.5 s). Looks took 1.76 s each: the moment looked at lay just before one of the
  original's keyframes (every 5.005 s), so 5 s of it were decoded each time. Now a look is made just after one (a test
  film here: 190 against 394 ms). Size: Runs compared the 3.28 run (five pieces, two hard ones late) with the 3.30 run
  (three pieces) and added 7.5 % bits; now runs are compared where all of them were measured. The analysis's keyframe
  lookup is under its time limit too (one analysis took 41 s).
- Found in the tests: a wrong check was taken back by working out again what had been counted, which could differ, so it
  stayed counted against the phone (which can make it work one piece at a time for nothing). Now taken back exactly.
- Not tested on the phone yet: how much cheaper a look is there, and the heat of a whole film.

## 3.32
- 3.31 on the OnePlus 10T: 729.5 s, heat 0→2, 469.8 MB, quality 93.7 (target 93), 61 of 61 seen, no crash. Most pieces
  were made with the screen on and the app in the background; the phone got hot and the app went one piece at a time.
- A full pass over the converter, the queue and the file handling (the user asked for one list, not one more each time):
  two at once checked heat (very hot), storage and battery only when a file started; one piece at a time when hot lasted
  5 minutes at most; looks, measuring and the next file's analysis went on while the phone rested; looks read the original
  twice where it holds pictures back (now learned per file); a resumed file lost the frame-time check and the light looks;
  a copied original's size was not counted for space; a half-copied file could stay in a chosen folder; measuring a file
  went on when converting started; Android's frame reader that keeps giving nothing is learned (FFmpeg first).
- Heat is simulated in the tests (hot, very hot), as are a kill and resume, full storage and a reader that gives nothing.
- Before release: all five machines passed (hot, very hot, kill and resume, a reader giving nothing, measuring stopped by the queue).

## 3.33
- 3.32 on the OnePlus 10T: 818 s, heat 0→2, 467.4 MB, but 4 of 61 pieces seen: 3.32 had moved the looks from 250 to 1250 ms after a
  keyframe, where reading from a second before no longer comes over that keyframe. That film's pictures are right only
  after a keyframe was read over. Back at 250 ms; before a piece is called faulty the original is read once more from
  12 s before. The emulator test now has films with a keyframe every 5 s and gives wrong pictures in the same way: 3.32's
  place is read wrong there, 3.33's right at the first reading.
- Every line of the app and its build was read again (the user asked for all of it), then changed in one go.
- Originals (the user will convert at night and have them replaced): the new file is looked for right before every removal,
  also from Before/after, History and Manage space; every piece made again late is looked at again; an original with
  subtitles or a second sound track stays; a copy is flushed to the storage before its original goes; black bars are
  cut only after every keyframe of the film was looked at.
- Whole nights: Android asks once, before the queue starts, whether the app may change the videos in it (createWriteRequest);
  then originals go with the screen off (until now they all waited for the app to be opened). Android 15's 6 hours for
  one kind of background work: changed over to the other kind after 5.5 (tested with a limit of 25 s). The wake lock is renewed.
  A queue the phone cut short goes on within a quarter of an hour (a job every 15 minutes while it is active). A file that
  stands still for 30 minutes is left. Short of room: a smaller file goes first. Rests between files are a seventh of the
  time worked (was up to a minute after every file). A battery from 43 °C counts as hot, from 46 °C as very hot.
- Learning: a kind or size not learned yet starts from what others needed (was 1.0 against 0.18 on this phone); the first
  three short files of a kind are measured (then one in eight), one that comes out far too low is made once more.
- Analysis: FFmpeg reads first, all points in one start, and measures motion, noise and detail (Android's readers gave
  nothing for two files in three, so everything was "general"). Calm videos keep their frames; only a screen that stands
  still in 98.5 % of a part's frames gets 10 a second.
- Faults that switched something off for ever get another chance after 3, 12, 27, 48 days.
- Found in the tests, before release: a time limit on FFmpeg ended as "read interrupted" and broke the analysis off.
- Found in the tests, before release: films whose pixels are not square (from DVDs) came out squeezed between black bars; the
  looks noticed and kept the original. Their shown size is read now.
- Not tested on the phone yet: all of it; above all replacing originals with the screen off on OxygenOS, and a whole night.

## 3.34
- 3.33 on the OnePlus 10T, four 480p films and one of 720p, set to delete originals for good: replacing them with the screen off works. But three
  of the films were made in ONE piece (FFmpeg and Android counted a keyframe's bytes differently, by one byte in the
  case the report kept), and a film in one piece was looked at for its first two hours only and never measured; its original went for good.
- Nothing goes for good any more unless the new file was measured at its beginning, middle and end before it was saved.
  Low = the original stays; not measurable = it goes to the trash instead. Also for originals 3.33 left waiting.
- A film in one piece is looked at every two minutes to its end (there was a limit of sixty places), also after a remake, and
  decoded at five places.
- Where the byte counts of the two readers differ, the picture's own bytes decide whether the film can be cut into pieces. The report keeps
  the last five such cases.
- A learned factor more than 2.5 times what its neighbours need (talking films at 480p: 1.20) is forgotten once and learned
  anew; learned as high again it stays.
- Pauses and waits (room, charger) are not counted as converting, in the report and in the app's estimates; the report
  says the highest heat and how long the phone rested for it.
- Pieces a frame off: one is made again to see whether it helps; the same again = no other piece is made again for it.
- Paused and the last waiting file cancelled: the service ends (it stayed behind, using up Android's daily background time).
- Not tested on the phone yet: whether the three films are cut into pieces now (the byte difference was only simulated),
  how warm the phone gets when they are made two pieces at once, and a whole night.

## 3.35
- 3.34 on the OnePlus 10T, a film of 2:41 h: 1489.9 → 408.9 MB in 778 s, 81 of 81 parts seen, measured 95 / 92 / 97 at its beginning, middle and
  end, highest heat 2. But its entry and work folder had been taken away while it was being made (a cancel that did not
  stop the work): the missing folder was taken for a fault of the chip (all of it made again in safe mode, one part at a
  time), and the finished film was unknown to the app, so its original stayed. Nothing was lost.
- One way to cancel, whatever the screen shows: the work ends first, then its entry and folder go. There were two, and one of them stopped nothing.
- One loop at a time, also across two lives of the service: started again while the last one was putting things away, both could
  work at once and one cleared what the other showed. A start in that moment is not lost any more either.
- A file whose entry is gone ends by itself within two seconds; a file that was finished all the same is entered again (its
  original stays). Reading through a long film before it is cut can be cancelled at once.
- The work folder deleted from outside: made again, the same settings, what was in it is made and looked at again.
- The report shows the learned factors in use ("~" = not learned yet, taken from neighbours).
- Not known for certain: the exact order of events on the phone that led to it. All ways found to it are closed and tested.
- Not tested on the phone yet: cancelling and starting quickly there; the three films of 3.33 made in one piece; a whole night.

## 3.36
- 3.35 on the OnePlus 10T, 40 films overnight: none failed, every part seen right; 22 originals gone for good (all measured), 5 in the
  trash, 12 kept because a place read low. Measuring before the original goes took 47 s a film (13 runs), 12 % of the time.
- Proof.kt decides about the original, part against part, before the parts are joined: beginning, middle and end, two places each,
  measured beside the chip when the phone is not warm, or else after the last part. The finished film is measured only when it is not made
  of parts (a minute at most).
- A part that reads low is made again with more bits (twice at most), looked at and measured again. Good now = its original
  may go, and two more parts are measured so that the film is not judged by the one put right. Better but not enough, or hardly more
  bits came out = the original stays. The same with clearly more bits = the smaller old part stays and the original goes to the
  trash, never for good: most likely the measuring is wrong there, but that is not certain. A short file: the same, as a whole.
- Not measured or measured low: never deleted for good (unchanged since 3.34).
- The first part alone no longer raises the whole film's bits (x1.30 on one film); a weak start is left out of the size and of the learning, and a
  second part is measured even on a warm phone when the first was far off.
- Cuts whose keyframe differs by up to eight bytes from Android's count are taken; farther apart, the picture's bytes decide (90 %
  alike). "Could not be read" is no longer called "another picture". Looks that then say faulty = one piece next time.
- The queue's log (started, waits for what, paused, stopped, closed, went on, done, with times and battery) in the report; the queue
  screen says why it stands still.
- A start in the very milliseconds the service ends is not lost.
- The function that makes a film was too big for Android's limit: parts of it are functions of their own now.
- Not tested on the phone yet: how long the measuring takes there now (hoped for: 15 s a film), how many originals are freed, the
  films cut one byte apart.
