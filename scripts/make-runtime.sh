#!/bin/sh
# Окружение для кнопок на macOS и Linux: runtime/<система>-<процессор>/ в папке переноса.
# Запускать на той же системе, где будут работать кнопки, один раз, с интернетом:
#   sh bz3x-ru-studio/scripts/make-runtime.sh
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
project=$(dirname -- "$here")
bundle=$(dirname -- "$project")
case "$(uname -s)" in
    Darwin) os=macos ;;
    *) os=linux ;;
esac
case "$(uname -m)" in
    arm64|aarch64) arch=arm64 ;;
    *) arch=x86_64 ;;
esac
runtime="$bundle/runtime/$os-$arch"
command -v uv >/dev/null 2>&1 || { echo "Нужен uv 0.12.21: https://docs.astral.sh/uv/" >&2; exit 1; }
uv python install 3.12
base=$(uv python find 3.12)
base_dir=$(dirname -- "$(dirname -- "$base")")
echo "Python 3.12: $base_dir -> $runtime/python"
rm -rf "$runtime/python" "$runtime/site"
mkdir -p "$runtime"
cp -R "$base_dir" "$runtime/python"
find "$runtime/python" -name __pycache__ -type d -prune -exec rm -rf {} +
rm -rf "$runtime/python"/lib/python3.12/site-packages/pip*
py="$runtime/python/bin/python3"
uv pip install --python "$py" --target "$runtime/site" --no-deps --require-hashes -r "$project/requirements.lock"
find "$runtime/site" -name __pycache__ -type d -prune -exec rm -rf {} +
"$py" -I -B -c "import sys; sys.path.insert(0, sys.argv[1]); from bz3x_studio.bundle import find_bundle, seal_code, seal_runtime; b = find_bundle(); print('окружение:', seal_runtime(b), 'файлов; код:', seal_code(b), 'файлов')" "$project/src"
echo "Готово: $runtime"
