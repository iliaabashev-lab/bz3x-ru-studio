#!/usr/bin/env bash
# Скачивает в сборку GitHub Actions библиотеку sherpa-onnx и модели. В репозитории их нет: они весят сотни мегабайт.
# Источник один: официальные выпуски k2-fsa/sherpa-onnx. Хеши каждого файла печатаются в журнал сборки.
set -euo pipefail
cd "$(dirname "$0")"
SHERPA=1.13.8
REL=https://github.com/k2-fsa/sherpa-onnx/releases/download
APP=app/src/main
TMP=$(mktemp -d)

get() { curl -fsSL --retry 4 --retry-delay 5 -o "$2" "$1"; sha256sum "$2"; }

# Библиотека: только arm64-v8a, процессор магнитолы SA8155P.
get "$REL/v$SHERPA/sherpa-onnx-v$SHERPA-android.tar.bz2" "$TMP/lib.tar.bz2"
mkdir -p "$TMP/lib" && tar xjf "$TMP/lib.tar.bz2" -C "$TMP/lib"
SO=$(find "$TMP/lib" -type d -name arm64-v8a | head -1)
[ -n "$SO" ] || { echo "в архиве нет arm64-v8a" >&2; exit 1; }
mkdir -p "$APP/jniLibs/arm64-v8a" && cp "$SO"/*.so "$APP/jniLibs/arm64-v8a/"
ls -la "$APP/jniLibs/arm64-v8a"

M="$APP/assets/models"
mkdir -p "$M/kws" "$M/asr" "$M/tts"

# Слух на имя: потоковая русская модель, работает непрерывно и мало грузит процессор.
get "$REL/asr-models/sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16.tar.bz2" "$TMP/kws.tar.bz2"
tar xjf "$TMP/kws.tar.bz2" -C "$TMP"
D="$TMP/sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16"
cp "$D/encoder.int8.onnx" "$D/decoder.onnx" "$D/joiner.int8.onnx" "$D/tokens.txt" "$M/kws/"

# Точный текст команды: GigaAM v3 с пунктуацией (ТЗ, раздел 5).
get "$REL/asr-models/sherpa-onnx-nemo-ctc-punct-giga-am-v3-russian-2025-12-16.tar.bz2" "$TMP/asr.tar.bz2"
tar xjf "$TMP/asr.tar.bz2" -C "$TMP"
D="$TMP/sherpa-onnx-nemo-ctc-punct-giga-am-v3-russian-2025-12-16"
cp "$D/model.int8.onnx" "$D/tokens.txt" "$M/asr/"

# Голос: мужской Piper ruslan; espeak-ng-data нужна ему для произношения.
get "$REL/tts-models/vits-piper-ru_RU-ruslan-medium.tar.bz2" "$TMP/tts.tar.bz2"
tar xjf "$TMP/tts.tar.bz2" -C "$TMP"
D="$TMP/vits-piper-ru_RU-ruslan-medium"
cp "$D/ru_RU-ruslan-medium.onnx" "$M/tts/model.onnx"
cp "$D/tokens.txt" "$M/tts/"
rm -rf "$APP/assets/espeak-ng-data" && cp -r "$D/espeak-ng-data" "$APP/assets/espeak-ng-data"

find "$M" -type f -exec sha256sum {} \;
du -sh "$APP/assets"
rm -rf "$TMP"
