#!/bin/sh
# Builds libsymbiotic_llama.so for the current machine into the directory given as $1.
set -eu
source_dir=$(cd "$(dirname "$0")" && pwd)
cmake -S "$source_dir" -B "$1" -DCMAKE_BUILD_TYPE=Release --log-level=WARNING
cmake --build "$1" --target symbiotic_llama --parallel "$(getconf _NPROCESSORS_ONLN)" -- -s
