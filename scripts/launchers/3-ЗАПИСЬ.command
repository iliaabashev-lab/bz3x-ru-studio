#!/bin/sh
# bZ3X-RU Studio, кнопка 3: запись модулей 1–4, перезагрузка, проверка, отчёт.
# Linux: sh 3-ЗАПИСЬ.command
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" run --ask-address
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
