#!/usr/bin/env bash
# Starts the pairing program for a Mac on this machine, for the emulator, and prints its pairing code.
#
# Needs LLAMA_SERVER (a llama-server program), MAC_PEER (symbiotic-mac-peer) and MODEL (a GGUF file).
set -euo pipefail

logs=$(mktemp -d)
wait_for() {
  for _ in $(seq 120); do
    "$@" >/dev/null 2>&1 && return
    sleep 1
  done
  cat "$logs"/*.log >&2
  exit 1
}

nohup "$LLAMA_SERVER" -m "$MODEL" --host 127.0.0.1 --port 8080 -c 2048 -np 1 >"$logs/server.log" 2>&1 </dev/null &
wait_for curl -fs http://127.0.0.1:8080/health
# An emulator reaches the machine it runs on at 10.0.2.2.
nohup "$MAC_PEER" --model-file "$MODEL" --host 10.0.2.2 --data "$logs/peer" --pair-token >"$logs/peer.log" 2>&1 </dev/null &
wait_for grep -A1 "Pairing code" "$logs/peer.log"
sleep 1
grep -A1 "Pairing code" "$logs/peer.log" | tail -1
