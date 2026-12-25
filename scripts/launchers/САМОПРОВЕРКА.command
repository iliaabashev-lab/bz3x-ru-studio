#!/bin/sh
# bZ3X-RU Studio, САМОПРОВЕРКА: дома перед выездом, без машины, кабелей и интернета.
# В машину и в порты ничего не отправляет.
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" selfcheck "$@"
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
