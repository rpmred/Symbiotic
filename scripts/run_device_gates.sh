#!/usr/bin/env bash
# Runs the acceptance gates on one connected device and collects the evidence.
#
# Usage: scripts/run_device_gates.sh [-s SERIAL] [-m MAC] [-k] [-n] [-l] [-b] [-c] [-u] [-o OUTPUT_DIR]
#   -k keeps the installed application and its models. By default they are removed first, because
#      gate 2 checks what a clean installation does.
#   -m runs gate 7, last, because a pairing code expires after ten minutes. MAC is the code, "ask" to
#      be asked for it at that point, or a program that prints it.
#   -n runs no gate and needs no model. Combine it with -l and -u.
#   -l also runs the logic tests of every module on the device.
#   -b also compares the schedulers under a mixed load. This takes several minutes.
#   -c adds a benchmark round with both models in memory at once. The pair is
#      measured first, and the round is refused if the two do not fit.
#   -u also runs the interface and render tests.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
apks="$root/app/build/outputs/apk"
serial=""; code=""; keep=0; benchmark=0; together=0; extra=0; gates=1; logic=0; out=""
while getopts "s:m:knlbcuo:" option; do
  case $option in
    s) serial=$OPTARG ;;
    m) code=$OPTARG ;;
    k) keep=1 ;;
    n) gates=0 ;;
    l) logic=1 ;;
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
device logcat -G 16M
device logcat -c

# The largest file in the staging area is the download itself.
downloaded() {
  device shell run-as $package find files/models/staging -type f -exec stat -c %s {} + 2>/dev/null |
    tr -d '\r' | sort -n | tail -1 | grep -E '^[0-9]+$' || echo 0
}

# Runs the tests that match a selection, such as "-e class NAME", and keeps the output under the
# given name. Extra arguments go to the tests.
suite() {
  local name=$1 target=$2 selection=$3
  shift 3
  device shell am instrument -w -r "$@" $selection "$target/androidx.test.runner.AndroidJUnitRunner" \
    </dev/null | tee "$out/instrumentation-$name.txt" || true
}

stopped=()
if [[ $keep == 0 && $gates == 1 ]]; then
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
if [[ $gates == 1 ]]; then
  suite gates $tests "-e class $package.DeviceGateTest" ${stopped[@]+"${stopped[@]}"}
  suite killed $tests "-e class $package.ProcessDeathTest#gate5_part1_dieWhileTheProposalIsWritten" -e processDeath die
  suite resumed $tests "-e class $package.ProcessDeathTest#gate5_part2_theNextProcessFinishesWithoutListeningAgain" -e processDeath resume
fi
if [[ $logic == 1 ]]; then
  packages=$(printf ",ai.symbiotic.%s" core adapter feature runtime tools)
  suite logic $tests "-e package ${packages#,}"
fi
if [[ -n $code ]]; then
  if [[ $code == ask ]]; then
    read -rp "Run symbiotic-mac-peer --pair-token on the Mac and enter its code: " code
  elif [[ -x $code ]]; then
    code=$("$code")
  fi
  suite mac $tests "-e class $package.DeviceGateTest#gate7_macRunsOnlyWhatMayLeaveThePhone" -e macPairingCode "'$code'"
fi
if [[ $benchmark == 1 ]]; then
  suite benchmark $tests "-e class $package.DeviceBenchmark" -e benchmark true -e coResidency "$([[ $together == 1 ]] && echo true || echo false)"
fi
if [[ $extra == 1 ]]; then
  suite interface $tests "-e class $package.SymbioticUiTest"
  suite pairing $tests "-e class $package.MacPairingTest"
  [[ $gates == 0 ]] || suite screen $tests "-e class $package.InferenceScreenTest"
  device install -r -g "$root/engine/media3/build/outputs/apk/androidTest/debug/media3-debug-androidTest.apk"
  suite render ai.symbiotic.engine.media3.test ""
fi

device logcat -d -v time >"$out/logcat.txt"
grep "SymbioticGate" "$out/logcat.txt" | grep -v "install DOWNLOADING" | tee "$out/notes.txt" || true
# A crash or a kill ends a suite without a result, so its reason goes to the output as well.
grep -E " (E/AndroidRuntime|F/DEBUG|F/libc) *\\(|(lowmemorykiller|lmkd).*$package|Killing [0-9]+:$package" "$out/logcat.txt" |
  head -150 | tee "$out/crashes.txt" || true
device exec-out run-as $package cat files/evidence/receipts.jsonl >"$out/receipts.jsonl" || true
device shell svc power stayon false

python3 "$root/scripts/summarize_gates.py" "$out"
