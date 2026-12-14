#!/bin/sh
# bZ3X-RU Studio, драйверы: на macOS и Linux драйверы ELS27 и отладки USB встроены в систему.
# Кнопка только проверяет это и закрывается.
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" drivers install "$@"
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
