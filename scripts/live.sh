#!/usr/bin/env bash
#
# Show a live video window from the Suear endoscope, relayed through an
# Android phone. The phone joins the scope's Wi-Fi and runs suear_snap -S,
# which writes MJPEG to stdout; adb exec-out carries it over USB to ffplay.
# Battery status lines from the client are shown in this terminal.
#
# Disclaimer: provided as is, with no warranty of correct function.
#
# Last modified: 2026-12-09 [2026-12-09]
# Written for: Linux (tested on Fedora with KDE Plasma on Wayland).
#
# Variable names are uppercased if the variable is read-only or if it is an
# external variable.

set -o errexit  # abort on nonzero exitstatus
set -o nounset  # abort on unbound variable
set -o pipefail # don't hide errors within pipes

# Global variables
readonly SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly LOCAL_BINARY="${SCRIPT_DIR}/../build/suear_snap-android-arm64"
readonly REMOTE_BINARY="/data/local/tmp/suear_snap"
readonly REMOTE_LOG="/data/local/tmp/suear_live.log"
readonly WINDOW_TITLE="Suear live"
serial=""
tail_pid=""

# Print usage information.
# Input: none. Output: usage text on stdout. Called by: parse_arguments.
function usage() {
  cat <<EOF
Usage: $(basename "$0") [-s SERIAL] [-h]

Open a live video window from the Suear endoscope via an Android phone
that is connected over USB and joined to the scope's Suear-XXXX Wi-Fi.
Close the window or press q in it to stop.

  -s SERIAL   adb serial of the phone (string). Default: the first USB
              device that adb lists.
  -h, --help  Show this help.
EOF
}

# Parse command-line options into globals.
# Input: script arguments. Output: sets serial; exits on -h or bad input.
# Called by: main.
function parse_arguments() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      -s)
        [[ $# -ge 2 && "$2" =~ ^[A-Za-z0-9._:-]+$ ]] \
          || { echo "error: -s needs a valid adb serial" >&2; exit 2; }
        serial="$2"
        shift 2
        ;;
      -h | --help) usage; exit 0 ;;
      *) echo "error: unknown option $1" >&2; usage >&2; exit 2 ;;
    esac
  done
}

# Pick the first USB-attached adb device when no serial was given.
# Input: none. Output: sets serial; exits if none found. Called by: main.
function select_device() {
  if [[ -z "$serial" ]]; then
    # USB devices show a usb: field in adb devices -l; Wi-Fi ones do not.
    serial="$(adb devices -l | awk '/ device .*usb:/ {print $1; exit}')"
  fi
  [[ -n "$serial" ]] \
    || { echo "error: no USB adb device found" >&2; exit 1; }
}

# Copy the client to the phone if missing or older than the local build.
# Input: none. Output: adb push progress on stderr. Called by: main.
function install_client() {
  [[ -f "$LOCAL_BINARY" ]] \
    || { echo "error: build $LOCAL_BINARY first" >&2; exit 1; }
  adb -s "$serial" push "$LOCAL_BINARY" "$REMOTE_BINARY" >/dev/null
  adb -s "$serial" shell chmod 755 "$REMOTE_BINARY"
}

# Stop the client on the phone so it doesn't keep streaming.
# Input: none. Output: none. Called by: trap on EXIT and ERR.
function cleanup() {
  if [[ -n "$serial" ]]; then
    # -x matches the process name only; -f would match this shell too.
    adb -s "$serial" shell 'pkill -x suear_snap' >/dev/null 2>&1 || true
  fi
  if [[ -n "$tail_pid" ]]; then
    kill "$tail_pid" 2>/dev/null || true
  fi
}

# Show the client's status log (battery etc.) from the phone in the terminal.
# Input: none. Output: log lines on stderr; sets tail_pid.
# Called by: main.
function follow_status_log() {
  adb -s "$serial" shell "true > $REMOTE_LOG"
  adb -s "$serial" shell -T "tail -f $REMOTE_LOG" </dev/null >&2 &
  tail_pid=$!
}

# Stream from the phone into ffplay with low-latency settings.
# Input: none. Output: video window; client status lines on stderr.
# Called by: main.
function stream_to_window() {
  # exec-out keeps the byte stream binary-clean (no tty translation), but
  # it merges the remote stderr into stdout, so stderr goes to a log file.
  # stdin must not be a terminal, or adb gives the remote command a pty
  # and the video bytes never reach the pipe.
  adb -s "$serial" exec-out "$REMOTE_BINARY -S 2>$REMOTE_LOG" </dev/null \
    | ffplay -hide_banner -loglevel error \
        -fflags nobuffer -flags low_delay -framedrop \
        -probesize 32 -analyzeduration 0 \
        -f mjpeg -window_title "$WINDOW_TITLE" -
}

# Entry point.
# Input: script arguments. Output: see stream_to_window. Called by: bottom.
function main() {
  parse_arguments "$@"
  select_device
  trap cleanup EXIT ERR
  install_client
  follow_status_log
  stream_to_window
}

main "$@"
