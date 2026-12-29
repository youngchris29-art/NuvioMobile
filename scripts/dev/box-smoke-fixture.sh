#!/usr/bin/env bash
#
# box-smoke-fixture.sh — the flat-grey fixture for the subtitle Style legs (S5-fix F1 to F3):
# iosApp/NuvioTVUITests/SubtitleStyleUITests.swift (mpv box, focus walk) and
# NativePlayerParityUITests.swift (Apple style sheet, German label leg).
#
# Usage: scripts/dev/box-smoke-fixture.sh [outdir]      (default: iosApp/build/smoke, gitignored)
#
# Files (an existing file is kept; delete one to regenerate it):
#   box-grey.mkv   1500 s, flat 0x808080 1280x720 h264 at 24 fps (keyframe every 2 s), silent stereo AAC 48 kHz,
#                  subtitle 0 "BOX SRT" (eng, SRT, default disposition), subtitle 1 "BOX ASS" (eng, styled ASS)
#   box-grey.srt   the "BOX SRT" cues: 150 back-to-back 4 s "ONE LINE CAPTION" cues (0-600 s),
#                  one two-line cue (600-720 s), then 160 back-to-back 3 s "SHORT CUE <n>" cues (720-1200 s)
#   box-grey.ass   the "BOX ASS" track: one yellow Arial 64 line with a blue outline, 1-590 s
#   box-audio14.mkv  the same video with 14 silent AAC tracks (fre, titled "French Québécois AC-3 5.1 @ 448
#                  Kb/s track <n>"), only the 12th with the default flag: for the audio popover leg in
#                  PlayerAudioSpeedUITests (URL as TEST_RUNNER_PLAYER_SMOKE_AUDIO14_URL)
#
# Serve the directory with the outer repo's range server and pass the file's URL to the legs as
# TEST_RUNNER_PLAYER_SMOKE_BOX_URL:
#   python3 "<outer repo>/scripts/device/range_server.py" <port> <outdir>
set -euo pipefail

for tool in ffmpeg ffprobe; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[box-fixture] $tool not found (brew install ffmpeg)" >&2; exit 1; }
done

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="${1:-$ROOT/iosApp/build/smoke}"
mkdir -p "$OUT"
cd "$OUT"
log() { echo "[box-fixture] $*"; }

if [[ ! -f box-grey.srt ]]; then
  awk 'function ts(s) { return sprintf("%02d:%02d:%02d,000", int(s / 3600), int(s / 60) % 60, s % 60) }
       BEGIN {
         n = 0
         for (i = 0; i < 150; i++) {
           n++; printf "%d\n%s --> %s\nONE LINE CAPTION\n\n", n, ts(i * 4), ts(i * 4 + 4)
         }
         n++; printf "%d\n%s --> %s\nTWO LINE CAPTION TOP\nAND THE SECOND LINE\n\n", n, ts(600), ts(720)
         for (i = 1; i <= 160; i++) {
           n++; printf "%d\n%s --> %s\nSHORT CUE %d\n", n, ts(717 + i * 3), ts(720 + i * 3), i
           if (i < 160) printf "\n"
         }
       }' > box-grey.srt.tmp
  mv box-grey.srt.tmp box-grey.srt
fi

if [[ ! -f box-grey.ass ]]; then
  cat > box-grey.ass.tmp <<'ASS'
[Script Info]
ScriptType: v4.00+
PlayResX: 1920
PlayResY: 1080

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Arial,64,&H0000FFFF,&H000000FF,&H00800000,&H00000000,0,0,0,0,100,100,0,0,1,4,0,2,10,10,40,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:01.00,0:09:50.00,Default,,0,0,0,,STYLED ASS LINE
ASS
  mv box-grey.ass.tmp box-grey.ass
fi

if [[ ! -f box-grey.mkv ]]; then
  log "box-grey.mkv (1500 s flat grey h264 + silent aac, BOX SRT default + BOX ASS)"
  ffmpeg -hide_banner -loglevel error -y \
    -f lavfi -i "color=c=0x808080:s=1280x720:r=24:d=1500" -f lavfi -i "anullsrc=r=48000:cl=stereo" \
    -i box-grey.srt -i box-grey.ass -map 0:v -map 1:a -map 2 -map 3 -t 1500 \
    -c:v libx264 -preset ultrafast -g 48 -pix_fmt yuv420p -c:a aac -b:a 64k -c:s:0 srt -c:s:1 ass \
    -metadata:s:s:0 language=eng -metadata:s:s:0 title="BOX SRT" \
    -metadata:s:s:1 language=eng -metadata:s:s:1 title="BOX ASS" \
    -disposition:s:0 default -disposition:s:1 0 box-grey.mkv.tmp.mkv
  mv box-grey.mkv.tmp.mkv box-grey.mkv
fi

if [[ ! -f box-audio14.mkv ]]; then
  log "box-audio14.mkv (1500 s flat grey h264 + 14 silent aac tracks, the 12th default)"
  maps=() meta=()
  for n in $(seq 1 14); do
    maps+=(-map 1:a)
    meta+=("-metadata:s:a:$((n - 1))" language=fre
           "-metadata:s:a:$((n - 1))" "title=French Québécois AC-3 5.1 @ 448 Kb/s track $n")
  done
  ffmpeg -hide_banner -loglevel error -y \
    -f lavfi -i "color=c=0x808080:s=1280x720:r=24:d=1500" -f lavfi -i "anullsrc=r=48000:cl=stereo" \
    -map 0:v "${maps[@]}" -t 1500 \
    -c:v libx264 -preset ultrafast -g 48 -pix_fmt yuv420p -c:a aac -b:a 64k \
    "${meta[@]}" -disposition:a 0 -disposition:a:11 default box-audio14.mkv.tmp.mkv
  mv box-audio14.mkv.tmp.mkv box-audio14.mkv
fi

log "done"
ffprobe -v error -show_entries stream=index,codec_type,codec_name:stream_tags=language,title:stream_disposition=default,forced:format=duration -of compact box-grey.mkv
