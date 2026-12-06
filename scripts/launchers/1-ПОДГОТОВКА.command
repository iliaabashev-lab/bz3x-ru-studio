#!/bin/sh
# bZ3X-RU Studio, кнопка 1. macOS: двойной щелчок. Linux: sh 1-ПОДГОТОВКА.command
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" setup --bundle "$here" --log "$here/setup-log.txt"
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
