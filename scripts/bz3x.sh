#!/bin/sh
# bZ3X-RU Studio: запуск командной строки из окружения, созданного scripts/dev-env.sh.
for data in "${BZ3X_STUDIO_HOME:-}" "$HOME/.bz3x-ru-studio" /Users/Shared/bz3x-ru-studio; do
    if [ -n "$data" ] && [ -x "$data/venv/bin/bz3x-studio" ]; then
        exec "$data/venv/bin/bz3x-studio" "$@"
    fi
done
echo "Окружение не найдено. Сначала выполните: sh scripts/dev-env.sh" >&2
exit 1
