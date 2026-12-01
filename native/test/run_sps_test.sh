#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Inversa
# Checks native/patches/h264_sps.h against streams from a real encoder (x264, through ffmpeg).
# Host only; ffmpeg is a test tool here, it never goes into the APK.
#
#   FFMPEG=/path/to/ffmpeg native/test/run_sps_test.sh
#
# For every stream: the rewritten SPS must declare max_num_reorder_frames = 0, every other SPS
# field must be unchanged, and (for streams without B frames, like Windows') the decoded frames
# must be identical. The same holds for the "no VUI at all" variant of each stream.
set -euo pipefail

FFMPEG=${FFMPEG:-ffmpeg}
HERE=$(cd "$(dirname "$0")" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

gcc -std=c11 -Wall -Wextra -Werror -O1 -fsanitize=address,undefined -o "$WORK/sps_tool" "$HERE/sps_tool.c"
TOOL="$WORK/sps_tool"
"$TOOL" selftest

# name | pixel format | size | encoder options | has B frames
CASES=(
  "baseline|yuv420p|1920x1080|-profile:v baseline|0"
  "main-nob|yuv420p|1920x1080|-profile:v main -bf 0|0"
  "high-nob-refs4|yuv420p|1920x1080|-profile:v high -bf 0 -refs 4|0"
  "high-bframes|yuv420p|1280x720|-profile:v high -bf 3|1"
  "high444|yuv444p|1920x1080|-profile:v high444 -bf 0|0"
  "scaling-matrix|yuv420p|1280x720|-profile:v high -bf 0 -x264-params cqm=jvt|0"
  "hrd|yuv420p|1280x720|-bf 0 -b:v 1500k -x264-params nal-hrd=vbr:vbv-maxrate=2000:vbv-bufsize=2000|0"
  "interlaced|yuv420p|1920x1080|-bf 0 -x264-params interlaced=1|0"
  "odd-size-colour|yuv420p|1366x768|-bf 0 -vf setsar=4/3 -color_primaries bt709 -color_trc bt709 -colorspace bt709|0"
  "zerolatency|yuv420p|1920x1080|-tune zerolatency|0"
)

# name = value pairs of the first SPS, as ffmpeg's own parser reads them
sps_fields() {
  "$FFMPEG" -v trace -i "$1" -c copy -bsf:v trace_headers -f null - 2>&1 |
    awk '/Sequence Parameter Set/{on=1; next} on && /Parameter Set|Slice|Access Unit|Supplemental/{exit}
         on { if (match($0, /[a-z_0-9\[\]]+ +[01]+ = -?[0-9]+$/)) { s=substr($0,RSTART,RLENGTH); gsub(/ +[01]+ = /," = ",s); print s } }'
}

frame_md5s() {
  "$FFMPEG" -v error -i "$1" -f framemd5 - 2>"$2" | grep -v '^#' | awk -F, '{print $NF}'
}

# fields that the rewrite adds or sets on purpose
RESTRICTION='^(rbsp_alignment_zero_bit|vui_parameters_present_flag|bitstream_restriction_flag|motion_vectors_over_pic_boundaries_flag|max_bytes_per_pic_denom|max_bits_per_mb_denom|log2_max_mv_length_horizontal|log2_max_mv_length_vertical|max_num_reorder_frames|max_dec_frame_buffering|aspect_ratio_info_present_flag|overscan_info_present_flag|video_signal_type_present_flag|chroma_loc_info_present_flag|timing_info_present_flag|nal_hrd_parameters_present_flag|vcl_hrd_parameters_present_flag|pic_struct_present_flag) ='

fail=0
check() { # label ref_stream fixed_stream has_bframes
  local label=$1 ref=$2 fixed=$3 bframes=$4
  local errs="$WORK/err"

  sps_fields "$ref" | grep -Ev "$RESTRICTION" > "$WORK/a" || true
  sps_fields "$fixed" | grep -Ev "$RESTRICTION" > "$WORK/b" || true
  if [ ! -s "$WORK/a" ] || ! diff -q "$WORK/a" "$WORK/b" >/dev/null; then
    echo "FAIL $label: SPS fields differ"; diff "$WORK/a" "$WORK/b" | head; fail=1; return
  fi
  local reorder
  reorder=$(sps_fields "$fixed" | awk -F' = ' '$1=="max_num_reorder_frames"{print $2}')
  if [ "$reorder" != "0" ]; then
    echo "FAIL $label: max_num_reorder_frames='$reorder'"; fail=1; return
  fi
  if [ "$bframes" = 0 ]; then
    frame_md5s "$ref" "$errs" > "$WORK/ma"
    frame_md5s "$fixed" "$errs" > "$WORK/mb"
    if [ -s "$errs" ]; then echo "FAIL $label: decoder complained"; cat "$errs"; fail=1; return; fi
    if [ ! -s "$WORK/ma" ] || ! diff -q "$WORK/ma" "$WORK/mb" >/dev/null; then
      echo "FAIL $label: decoded frames differ"; fail=1; return
    fi
  fi
  echo "ok   $label  ($(wc -l < "$WORK/a") SPS fields unchanged$([ "$bframes" = 0 ] && echo ", $(wc -l < "$WORK/ma") frames identical"))"
}

for c in "${CASES[@]}"; do
  IFS='|' read -r name pix size opts bframes <<< "$c"
  src="$WORK/$name.h264"
  # shellcheck disable=SC2086
  "$FFMPEG" -v error -f lavfi -i "testsrc2=size=$size:rate=30" -frames:v 12 -pix_fmt "$pix" \
    -c:v libx264 $opts -f h264 "$src"
  echo "     $name: $("$TOOL" info "$src")"

  "$TOOL" fix "$src" "$WORK/$name.fixed.h264" > /dev/null
  check "$name" "$src" "$WORK/$name.fixed.h264" "$bframes"

  "$TOOL" strip "$src" "$WORK/$name.novui.h264"
  "$TOOL" fix "$WORK/$name.novui.h264" "$WORK/$name.novui.fixed.h264" > /dev/null
  check "$name, no VUI" "$WORK/$name.novui.h264" "$WORK/$name.novui.fixed.h264" "$bframes"

  # A delimiter at the very end of the file opens an empty access unit, which ffmpeg reports;
  # what matters is that every picture still decodes to the same pixels.
  "$TOOL" fix "$src" "$WORK/$name.aud.h264" aud > /dev/null
  if [ "$bframes" = 0 ]; then
    frame_md5s "$WORK/$name.fixed.h264" /dev/null > "$WORK/ma"
    frame_md5s "$WORK/$name.aud.h264" /dev/null > "$WORK/mb"
    if ! diff -q "$WORK/ma" "$WORK/mb" >/dev/null; then
      echo "FAIL $name: frames differ with AUD appended"; fail=1
    else
      echo "ok   $name, AUD appended  ($(wc -l < "$WORK/mb") frames identical)"
    fi
  fi
done

[ $fail = 0 ] && echo "ALL PASSED" || { echo "FAILURES"; exit 1; }
