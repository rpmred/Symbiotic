#!/usr/bin/env bash
# The model server and both proof APKs must already be running/installed. See docs/DEVICE_GATES.md.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
phone=${1:?Usage: check_paired_mac.sh SERIAL MODEL_FILE [SERVER_URL] [MODEL_ID]}
weights=${2:?Give the file backing the model served on this Mac}
server=${3:-http://127.0.0.1:8080}
port=${MAC_PORT:-18790}
voice=${MESH_VOICE:-phonon-31m-en}
[[ $voice == phonon-31m-en || $voice == kokoro-82m ]] || exit 2
[[ $port =~ ^[0-9]{1,5}$ ]] || exit 2
pkg=ai.symbiotic.app.proof
adb_phone() { adb -s "$phone" "$@"; }
adb_phone shell run-as "$pkg" test ! -f no_backup/paired-mac.json || {
  echo "Requires the isolated proof APK with no existing pairing." >&2
  exit 1
}
mkdir -p build
out=$(mktemp -d build/paired-mac.XXXXXX)
echo "Results in $out"
adb_phone shell getprop ro.product.model >"$out/device.txt"
adb_phone shell getprop ro.build.fingerprint >>"$out/device.txt"
adb_phone shell getprop ro.kernel.qemu >>"$out/device.txt"
git rev-parse HEAD >"$out/runner-commit.txt"
git status --porcelain --untracked-files=normal >"$out/runner-status.txt"
verify_apk() {
  local path hash expected
  path=$(adb_phone shell pm path "$1" | tr -d '\r' | sed -n '1s/^package://p')
  [[ $path == /data/app/*/base.apk ]] || exit 1
  hash=$(adb_phone shell sha256sum "$path" | awk '{print $1}')
  expected=$(shasum -a 256 "$2" | awk '{print $1}')
  if [[ $hash != "$expected" ]]; then
    echo "Installed $1 differs from $2. Reinstall the proof APKs." >&2
    exit 1
  fi
  echo "$hash  $1" >>"$out/apks.sha256"
}
verify_apk "$pkg" app/build/outputs/apk/debug/app-debug.apk
verify_apk "$pkg.test" app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
private=$(mktemp -d)
args=(--model-file "$weights" --server "$server" --data "$private" --port "$port")
if [[ -n ${4:-} ]]; then args+=(--model-id "$4"); fi

peer=
stop_peer() {
  if [[ -n $peer ]]; then
    kill "$peer" 2>/dev/null || true
    wait "$peer" || true
    peer=
  fi
}
# Some OEMs freeze even instrumented foreground services. Opt in on a dedicated test device.
monitor=
watch_for_freeze() {
  local uid=$1
  while sleep 3; do
    if adb_phone shell "cat /sys/fs/cgroup/apps/uid_$uid/pid_*/cgroup.events 2>/dev/null" | grep -q '^frozen 1'; then
      date -u >>"$out/foreground-resumes.txt"
      adb_phone shell "input keyevent KEYCODE_WAKEUP; am start -n $pkg/ai.symbiotic.app.MainActivity"         >>"$out/foreground-resumes.txt" 2>&1 || return
    fi
  done
}
paired=false
# shellcheck disable=SC2329  # Invoked by the EXIT trap.
finish() {
  local status=$?
  trap - EXIT
  stop_peer
  rm -rf "$private"
  if $paired; then check_step forgetInterruptedProof || status=1; fi
  if [[ -n $monitor ]]; then
    kill "$monitor" 2>/dev/null || true
    wait "$monitor" || true
  fi
  python3 scripts/verify_mesh.py "$out" || status=1
  exit "$status"
}
trap finish EXIT
start_peer() {
  local marker=$1
  shift
  tools/mac-peer/build/install/symbiotic-mac-peer/bin/symbiotic-mac-peer "${args[@]}" "$@" >"$private/log" 2>&1 &
  peer=$!
  for _ in {1..90}; do
    sleep 1
    kill -0 "$peer" 2>/dev/null || break
    if grep -q "$marker" "$private/log"; then return; fi
  done
  grep -v 'Code:' "$private/log" >&2
  exit 1
}
check_step() {
  local method=$1 class=MeshSpeechTest
  case $method in
    installVerifySwitchUnload|automaticPlacement) class=MeshRuntimeTest ;;
    gate*) class=DeviceGateTest ;;
  esac
  shift
  adb_phone shell timeout 900 am instrument -w -e class "ai.symbiotic.app.$class#$method" \
    -e meshProof "${out##*/}" "$@" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/$method.txt" || return 1
  grep -Eq '^ai.symbiotic.app.[A-Za-z]+Test:(MESH_FIRST_TOKEN)?\.$' "$out/$method.txt" &&
    grep -Fxq 'OK (1 test)' "$out/$method.txt"
}

# Capture reports even when a check fails. The verifier rejects missing or stale results.
collect() {
  local file=$1
  if ! adb_phone shell -T run-as "$pkg" cat "files/mesh-speech/$file" >"$out/$file"; then
    rm -f "$out/$file"
  fi
}

if [[ ${MESH_RESUME_FROZEN:-0} == 1 ]]; then
  app_uid=$(adb_phone shell pm list packages -U "$pkg" | awk -v p="package:$pkg" '$1==p {sub("uid:", "", $2); print $2}')
  [[ $app_uid =~ ^[0-9]+$ ]]
  watch_for_freeze "$app_uid" &
  monitor=$!
fi
result=0
for method in installVerifySwitchUnload gate4b_cancelStopsTheEngineAndTheNextJobRuns \
  gate4c_aDeadWorkerDoesNotTakeTheApplicationDown gate4d_aMissingPinnedModelFailsVisibly gate6d_lowMemoryUnloadsIdleModels; do
  check_step "$method" || result=1
done
collect lifecycle.json

pair_args=(--pair --console)
if [[ -n ${PHONE_IP:-} ]]; then pair_args+=(--advertise-to "$PHONE_IP"); fi
start_peer 'Code:' "${pair_args[@]}"
pin=$(awk '/Code:/{pin=$NF}END{print pin}' "$private/log")
paired=true
check_step pairAndGenerate -e macPort "$port" -e macPin "$pin"

# Cut the peer process only after Android has received a real token. Never touch the phone's network.
check_step losePeerDuringGeneration &
stream=$!
while kill -0 "$stream" 2>/dev/null && ! grep -qs 'MESH_FIRST_TOKEN' "$out/losePeerDuringGeneration.txt"; do
  sleep 0.05
done
if grep -qs 'MESH_FIRST_TOKEN' "$out/losePeerDuringGeneration.txt"; then
  kill -KILL "$peer"
  wait "$peer" 2>/dev/null || true
  peer=
else
  result=1
  stop_peer
fi
wait "$stream" || result=1
check_step unavailableMacFailsWithoutLocalFallback || result=1
start_peer 'Listening on port'
check_step recoverInterruptedJobOnce || result=1
collect recovery.json
check_step automaticPlacement || result=1
collect placement.json
if check_step reconnectAndCheckAnnouncements -e ttsId "$voice"; then
  paired=false
else
  result=1
fi
for place in garden museum train ferry; do
  collect "$place.wav"
  collect "$place.json"
done
exit "$result"
