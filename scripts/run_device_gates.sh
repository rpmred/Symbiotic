#!/usr/bin/env bash
# Runs the acceptance gates on one connected device and collects the evidence.
#
# Usage: scripts/run_device_gates.sh [-s SERIAL] [-m MAC_PAIRING_CODE] [-k] [-b] [-c] [-o OUTPUT_DIR]
#   -k keeps the installed application and its models. By default they are removed first, because
#      gate 2 checks what a clean installation does.
#   -b also compares the schedulers under a mixed load. This takes several minutes.
#   -c adds a benchmark round with both models in memory at once. Use it only where they fit.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
apks="$root/app/build/outputs/apk"
serial=""; code=""; keep=0; benchmark=0; together=0; out=""
while getopts "s:m:kbco:" option; do
  case $option in
    s) serial=$OPTARG ;;
    m) code=$OPTARG ;;
    k) keep=1 ;;
    b) benchmark=1 ;;
    c) benchmark=1; together=1 ;;
    o) out=$OPTARG ;;
    *) exit 2 ;;
  esac
done
device() { adb ${serial:+-s "$serial"} "$@"; }

package=ai.symbiotic.app
model=$(device shell getprop ro.product.model | tr -d '\r')
kind=physical
[[ $(device shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]] && kind=emulator
out=${out:-"$root/build/gates/${model// /_}-$(date +%Y%m%d-%H%M%S)"}
mkdir -p "$out"

if [[ $keep == 0 ]]; then device uninstall $package >/dev/null 2>&1 || true; fi
device install -r -g "$apks/debug/app-debug.apk"
device install -r -g "$apks/androidTest/debug/app-debug-androidTest.apk"
{
  echo "device: $model ($kind)"
  echo "build: $(device shell getprop ro.build.fingerprint | tr -d '\r')"
  echo "memory: $(device shell grep MemTotal /proc/meminfo | tr -d '\r')"
  echo "commit: $(git -C "$root" rev-parse HEAD)"
} | tee "$out/device.txt"

device shell svc power stayon true
device logcat -c
status=0
device shell am instrument -w -r ${code:+-e macPairingCode "$code"} -e benchmark "$([[ $benchmark == 1 ]] && echo true || echo false)" \
  -e coResidency "$([[ $together == 1 ]] && echo true || echo false)" \
  -e class "$package.DeviceGateTest,$package.DeviceBenchmark" \
  $package.test/androidx.test.runner.AndroidJUnitRunner | tee "$out/instrumentation.txt" || status=$?
device logcat -d -v time >"$out/logcat.txt"
grep "SymbioticGate" "$out/logcat.txt" >"$out/notes.txt" || true
device exec-out run-as $package cat files/evidence/receipts.jsonl >"$out/receipts.jsonl" || true
device shell svc power stayon false

python3 "$root/scripts/summarize_gates.py" "$out"
exit "$status"
