#!/bin/sh
# Окружение bZ3X-RU Studio на macOS и Linux: Python 3.12 и зависимости строго по uv.lock.
set -eu
quiet=${1:-}  # --quiet: без подсказок в конце (так зовёт кнопка 1)
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
if ! command -v uv >/dev/null 2>&1; then
    echo "Не найден uv. Установите его командой:"
    echo "  curl -LsSf https://astral.sh/uv/0.12.21/install.sh | sh"
    echo "и откройте новый терминал."
    exit 1
fi
safe() { printf '%s' "$1" | grep -Eq '^[A-Za-z0-9._~/-]{1,100}$'; }
data=${BZ3X_STUDIO_HOME:-$HOME/.bz3x-ru-studio}
if ! safe "$data" && [ -z "${BZ3X_STUDIO_HOME:-}" ] && [ "$(uname -s)" = "Darwin" ]; then
    data=/Users/Shared/bz3x-ru-studio
fi
if ! safe "$data"; then
    echo "Папка данных '$data' не подходит: нужна латиница без пробелов, до 100 символов."
    echo "Задайте другую: export BZ3X_STUDIO_HOME=/opt/bz3x-studio"
    exit 1
fi
export UV_PROJECT_ENVIRONMENT="$data/venv"
cd "$root"
if [ "$quiet" = "--quiet" ]; then
    # Кнопке 1 инструменты разработчика (pytest, mypy, ruff) не нужны.
    UV_LINK_MODE=copy uv sync --locked --no-dev -q
    exit 0
fi
uv sync --locked
"$UV_PROJECT_ENVIRONMENT/bin/bz3x-studio" paths
echo
echo "Готово. Команды запускаются так: sh scripts/bz3x.sh twin doctor"
echo "Если папку проекта перенесли в другое место, запустите этот скрипт ещё раз."
