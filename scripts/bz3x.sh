#!/bin/sh
# bZ3X-RU Studio на macOS и Linux: Python и библиотеки только из папки переноса.
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
bundle=$(dirname -- "$(dirname -- "$here")")
case "$(uname -s)" in
    Darwin) os=macos ;;
    *) os=linux ;;
esac
case "$(uname -m)" in
    arm64|aarch64) arch=arm64 ;;
    *) arch=x86_64 ;;
esac
py="$bundle/runtime/$os-$arch/python/bin/python3"
if [ ! -x "$py" ]; then
    echo "Нет окружения $bundle/runtime/$os-$arch: его собирает scripts/make-runtime.sh на такой же системе (MISSING_ASSETS.md, пункт 3)." >&2
    exit 1
fi
PYTHONUNBUFFERED=1 exec "$py" -I -X utf8 "$here/bz3x_boot.py" "$@"
