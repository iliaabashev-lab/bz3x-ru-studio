#!/bin/sh
# bZ3X-RU Studio, кнопка 2. macOS: двойной щелчок. Linux: sh 2-МАШИНА.command
cd "$(dirname "$0")" || exit 1
sh bz3x-ru-studio/scripts/button-car.sh
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
