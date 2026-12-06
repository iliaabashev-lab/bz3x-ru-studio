#!/bin/sh
# Кнопка 2 на macOS и Linux: проверка машины (Фаза 0, только чтение).
set -u
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
echo "bZ3X-RU Studio: проверка машины. В машине ничего не меняется, программа только читает."
echo
echo "Машина подключена кабелем USB: просто нажмите Enter."
printf "Машина подключена по Wi-Fi: введите её IP-адрес и нажмите Enter: "
address=""
read -r address || address=""
if [ -n "$address" ]; then
    PYTHONUNBUFFERED=1 exec sh "$here/bz3x.sh" car check --open --address "$address"
fi
PYTHONUNBUFFERED=1 exec sh "$here/bz3x.sh" car check --open
