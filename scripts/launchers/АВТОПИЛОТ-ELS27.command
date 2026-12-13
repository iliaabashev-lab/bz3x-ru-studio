#!/bin/sh
# bZ3X-RU Studio, автопилот: кабель ELS27 в разъём OBD, кабель USB к магнитоле, весь визит одним запуском.
# Ключи передаются дальше: --dry-run, --clear-dtc, --hard-reset, --adb-address IP:5039.
# macOS: двойной щелчок. Linux: sh АВТОПИЛОТ-ELS27.command [ключи]
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" autopilot "$@"
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
