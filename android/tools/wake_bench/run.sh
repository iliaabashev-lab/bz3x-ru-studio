#!/usr/bin/env bash
# Проверка слова «Той» в облаке: настоящие модели приложения, четыре голоса, шум дороги и живая русская речь.
# run.sh <папка отчёта>. Запускается после android/fetch.sh из корня репозитория.
set -euo pipefail
OUT=$1; mkdir -p "$OUT"
HERE=android/tools/wake_bench; SRC=android/app/src/main/java; TMP=$(mktemp -d)
REL=https://github.com/k2-fsa/sherpa-onnx/releases/download
VER=$(grep -oP '^SHERPA=\K.*' android/fetch.sh)
get() { curl -fsSL --retry 4 --retry-delay 5 -o "$2" "$1"; sha256sum "$2"; }

get "$REL/v$VER/sherpa-onnx-v$VER-linux-x64-jni.tar.bz2" "$TMP/jni.tar.bz2"
tar xjf "$TMP/jni.tar.bz2" -C "$TMP"
SO=$(dirname "$(find "$TMP" -name 'libsherpa-onnx-jni.so' | head -1)")
mkdir -p "$TMP/voices"
for V in ruslan denis dmitri irina; do
  get "$REL/tts-models/vits-piper-ru_RU-$V-medium.tar.bz2" "$TMP/v.tar.bz2"
  tar xjf "$TMP/v.tar.bz2" -C "$TMP/voices"
done

# Живая речь: открытый набор FLEURS (Google, CC BY 4.0), русские записи разных людей.
command -v ffmpeg > /dev/null || { sudo apt-get update -q > /dev/null; sudo apt-get install -y -q ffmpeg > /dev/null; }
SPEECH="$TMP/speech.s16"; : > "$SPEECH"
for PART in dev test; do
  get "https://huggingface.co/datasets/google/fleurs/resolve/main/data/ru_ru/audio/$PART.tar.gz" "$TMP/f.tar.gz"
  mkdir -p "$TMP/wav" && tar xzf "$TMP/f.tar.gz" -C "$TMP/wav"
  find "$TMP/wav" -name '*.wav' | sort | sed "s/.*/file '&'/" > "$TMP/list.txt"
  ffmpeg -nostdin -v error -f concat -safe 0 -i "$TMP/list.txt" -ac 1 -ar 16000 -f s16le - >> "$SPEECH"
  rm -rf "$TMP/wav"
done
ls -la "$SPEECH"

MORE=()
if [ -n "${TUNE:-}" ]; then
  # Подбор настроек: нужен ещё искатель слова той же библиотеки, приложение им не пользуется.
  get "https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v$VER/sherpa-onnx/kotlin-api/KeywordSpotter.kt" "$TMP/KeywordSpotter.kt"
  MORE=("$TMP/KeywordSpotter.kt" "$HERE/Tune.kt"); cp "$TMP/KeywordSpotter.kt" "$OUT/"
fi
kotlinc -nowarn -include-runtime -d "$TMP/bench.jar" "${MORE[@]}" "$HERE"/stub/*.kt "$HERE/Bench.kt" "$SRC"/com/k2fsa/sherpa/onnx/*.kt \
  "$SRC"/ru/bz3x/assistant/voice/{Dsp,WakeEar,WakeWord}.kt
if [ -n "${TUNE:-}" ]; then
  java -Xmx6g -Djava.library.path="$SO" -cp "$TMP/bench.jar" TuneKt android/app/src/main/assets/models "$TMP/voices" "$SPEECH" "$OUT/tune.tsv"
  gzip -f "$OUT/tune.tsv"; exit 0
fi
java -Xmx5g -Djava.library.path="$SO" -cp "$TMP/bench.jar" BenchKt android/app/src/main/assets/models "$TMP/voices" "$SPEECH" "$OUT/wake.txt"
