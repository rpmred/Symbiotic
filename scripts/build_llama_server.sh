#!/bin/sh
# Builds llama-server from the same pinned llama.cpp that the application uses, into the file given as $1.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
# Configuring the JNI library downloads the source and checks its hash.
cmake -S "$root/runtime/llamacpp-engine/src/main/cpp" -B "$work/source" -DCMAKE_BUILD_TYPE=Release --log-level=WARNING
cmake -S "$work/source/_deps/llama_source-src/vendor/llama.cpp" -B "$work/server" -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=OFF -DGGML_NATIVE=OFF -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_APP=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_OPENSSL=OFF --log-level=WARNING
cmake --build "$work/server" --target llama-server --parallel "$(getconf _NPROCESSORS_ONLN)"
cp "$work/server/bin/llama-server" "$1"
