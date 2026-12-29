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
private=$(mktemp -d)
echo "Results in $out"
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
paired=false
trap 'stop_peer; rm -rf "$private"; if $paired; then check_step forgetInterruptedProof || true; fi' EXIT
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
  local method=$1
  shift
  adb_phone shell am instrument -w -e class "ai.symbiotic.app.MeshSpeechTest#$method" \
    -e meshProof "${out##*/}" "$@" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/$method.txt"
  grep -q 'OK (1 test)' "$out/$method.txt"
}

pair_args=(--pair --console)
if [[ -n ${PHONE_IP:-} ]]; then pair_args+=(--advertise-to "$PHONE_IP"); fi
start_peer 'Code:' "${pair_args[@]}"
pin=$(awk '/Code:/{pin=$NF}END{print pin}' "$private/log")
paired=true
check_step pairAndGenerate -e macPort "$port" -e macPin "$pin"
stop_peer
check_step unavailableMacFailsWithoutLocalFallback
start_peer 'Listening on port'
result=0
check_step reconnectAndCheckAnnouncements -e ttsId "$voice" || result=1
if [[ $result == 0 ]]; then paired=false; fi
for place in garden museum; do
  for ext in wav json; do
    file="$place.$ext"
    if ! adb_phone shell -T run-as "$pkg" cat "files/mesh-speech/$file" >"$out/$file"; then
      rm -f "$out/$file"
      result=1
    fi
  done
done
exit "$result"
