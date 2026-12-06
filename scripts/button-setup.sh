#!/bin/sh
# Кнопка 1 на macOS и Linux: uv, окружение Python по uv.lock и bz3x-studio setup.
set -eu
bundle=$(CDPATH= cd -- "${1:?укажите папку переноса}" && pwd)
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
log="$bundle/setup-log.txt"
echo "bZ3X-RU Studio: подготовка ноутбука. Журнал: $log"
echo
if ! command -v uv >/dev/null 2>&1 && [ -x "$HOME/.local/bin/uv" ]; then
    PATH="$HOME/.local/bin:$PATH"
    export PATH
fi
if ! command -v uv >/dev/null 2>&1; then
    echo "Ставлю uv 0.12.21 (нужен интернет, около 20 МБ) ..."
    url=https://astral.sh/uv/0.12.21/install.sh
    if command -v curl >/dev/null 2>&1; then
        curl -LsSf "$url" | sh || true
    else
        wget -qO- "$url" | sh || true
    fi
    PATH="$HOME/.local/bin:$PATH"
    export PATH
    if ! command -v uv >/dev/null 2>&1; then
        echo "uv не скачался. Подключите интернет и нажмите кнопку 1 ещё раз."
        exit 1
    fi
fi
echo "Окружение Python (в первый раз нужен интернет, около 100 МБ) ..."
sh "$here/dev-env.sh" --quiet
PYTHONUNBUFFERED=1 sh "$here/bz3x.sh" setup --bundle "$bundle" --log "$log"
