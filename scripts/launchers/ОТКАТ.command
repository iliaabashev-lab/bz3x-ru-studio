#!/bin/sh
# bZ3X-RU Studio, ОТКАТ: те же два кабеля, что у автопилота (ELS27 в OBD, USB к магнитоле).
# Всё, что программа записала в эту машину, возвращается по журналам, затем магнитола перезагружается.
# Ключи передаются дальше: --dry-run (только показать, что вернётся), --adb-address IP:5039.
# macOS: двойной щелчок. Linux: sh ОТКАТ.command [ключи]
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
sh "$here/bz3x-ru-studio/scripts/bz3x.sh" autopilot --undo "$@"
printf '\nНажмите Enter, чтобы закрыть окно. '
read -r _ || true
