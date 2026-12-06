#!/bin/sh
# bZ3X-RU Studio, кнопка 1. macOS: двойной щелчок. Linux: sh 1-ПОДГОТОВКА.command
cd "$(dirname "$0")" || exit 1
sh bz3x-ru-studio/scripts/button-setup.sh "$(pwd)"
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
