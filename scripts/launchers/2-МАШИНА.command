#!/bin/sh
# bZ3X-RU Studio, кнопка 2: проверка машины, только чтение. Linux: sh 2-МАШИНА.command
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" car check --open --ask-address
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
