#!/bin/sh
set -eu
upstream="$1"
dest="$2"
pin=88f0b1bd06cbe3c4f207f4328be9830664d94d60
here=$(cd "$(dirname "$0")" && pwd)
if ! git -C "$upstream" cat-file -e "$pin^{commit}" 2>/dev/null; then
  echo "Cutchemist $pin required. Set -PcutchemistDir to a checkout of maceip/home-ai-lab containing that revision." >&2
  exit 1
fi
mkdir -p "$dest"
tmp=$(mktemp -d "$dest/.prepare.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
git -C "$upstream" archive "$pin" build-logic gradle/libs.versions.toml gradle.properties settings.gradle.kts core-contract core-capture core-runtime core-ml lab-experiments shared/src/commonMain/kotlin/ai/cut/chemist/ProbedTaskModels.kt shared/src/commonMain/kotlin/ai/cut/chemist/ProcessGraph.kt shared/src/androidMain/kotlin/ai/cut/chemist/ProcessGraph.android.kt androidApp/src/main/kotlin/ai/cut/chemist/JobExecutorWorker.kt > "$tmp/source.tar"
tar -xf "$tmp/source.tar" -C "$tmp"
rm "$tmp/source.tar"
sed '/^val localRikkaUiPromptKit/,$d' "$tmp/settings.gradle.kts" > "$tmp/base"
echo 'include(":core-contract", ":core-capture", ":core-runtime", ":lab-experiments", ":core-ml", ":shared")' >> "$tmp/base"
mv "$tmp/base" "$tmp/settings.gradle.kts"
cp "$here/graph.gradle.kts" "$tmp/shared/build.gradle.kts"
if [ -s "$here/android.patch" ]; then
  (cd "$tmp" && patch -s -p1 < "$here/android.patch")
fi
mv "$tmp/androidApp/src/main/kotlin/ai/cut/chemist/JobExecutorWorker.kt" "$tmp/shared/src/androidMain/kotlin/ai/cut/chemist/"
mv "$tmp" "$dest/$3"
