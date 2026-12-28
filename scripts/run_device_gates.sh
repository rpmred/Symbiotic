#!/usr/bin/env bash
# Runs the acceptance gates on one connected device and collects the evidence.
#
# Usage: scripts/run_device_gates.sh [-s SERIAL] [-m MAC_PAIRING_CODE] [-k] [-b] [-c] [-u] [-o OUTPUT_DIR]
#   -k keeps the installed application and its models. By default they are removed first, because
#      gate 2 checks what a clean installation does.
#   -b also compares the schedulers under a mixed load. This takes several minutes.
#   -c adds a benchmark round with both models in memory at once. The pair is
#      measured first, and the round is refused if the two do not fit.
#   -u also runs the interface and render tests.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
apks="$root/app/build/outputs/apk"
serial=""; code=""; keep=0; benchmark=0; together=0; extra=0; out=""
while getopts "s:m:kbcuo:" option; do
  case $option in
    s) serial=$OPTARG ;;
    m) code=$OPTARG ;;
    k) keep=1 ;;
    b) benchmark=1 ;;
    c) benchmark=1; together=1 ;;
    u) extra=1 ;;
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

# The largest file in the staging area is the download itself.
downloaded() {
  device shell run-as $package find files/models/staging -type f -exec stat -c %s {} + 2>/dev/null |
    tr -d '\r' | sort -n | tail -1 | grep -E '^[0-9]+$' || echo 0
}

# Runs test classes and keeps the output under the given name. Extra arguments go to the tests.
suite() {
  local name=$1 target=$2 classes=$3
  shift 3
  device shell am instrument -w -r "$@" ${classes:+-e class "$classes"} "$target/androidx.test.runner.AndroidJUnitRunner" \
    </dev/null | tee "$out/instrumentation-$name.txt" || true
}

stopped=()
if [[ $keep == 0 ]]; then
  # Gate 2: stop the application in the middle of its first download.
  device shell am start -W -n $package/.MainActivity
  for _ in $(seq 60); do
    [[ $(downloaded) -gt 20000000 ]] && break
    sleep 1
  done
  device shell am force-stop $package
  bytes=$(downloaded)
  echo "stopped the application after $bytes downloaded bytes"
  [[ $bytes -gt 0 ]] && stopped=(-e stoppedAt "$bytes")
fi

tests=$package.test
suite gates $tests $package.DeviceGateTest ${stopped[@]+"${stopped[@]}"} ${code:+-e macPairingCode "$code"}
suite killed $tests "$package.ProcessDeathTest#gate5_part1_dieWhileTheProposalIsWritten" -e processDeath die
suite resumed $tests "$package.ProcessDeathTest#gate5_part2_theNextProcessFinishesWithoutListeningAgain" -e processDeath resume
if [[ $benchmark == 1 ]]; then
  suite benchmark $tests $package.DeviceBenchmark -e benchmark true -e coResidency "$([[ $together == 1 ]] && echo true || echo false)"
fi
if [[ $extra == 1 ]]; then
  suite interface $tests $package.SymbioticUiTest
  device install -r -g "$root/engine/media3/build/outputs/apk/androidTest/debug/media3-debug-androidTest.apk"
  suite render ai.symbiotic.engine.media3.test ""
fi

device logcat -d -v time >"$out/logcat.txt"
grep "SymbioticGate" "$out/logcat.txt" | grep -v "install DOWNLOADING" | tee "$out/notes.txt" || true
device exec-out run-as $package cat files/evidence/receipts.jsonl >"$out/receipts.jsonl" || true
device shell svc power stayon false

python3 "$root/scripts/summarize_gates.py" "$out"
