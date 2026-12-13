#!/bin/sh
# bZ3X-RU Studio, кнопка 0: флешка с прошивкой для штатного обновления машины. Linux: sh 0-ФЛЕШКА.command
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" firmware usb --ask-drive
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
