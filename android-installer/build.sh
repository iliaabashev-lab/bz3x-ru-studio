#!/usr/bin/env bash
# Сборка helper.dex для bЗ3X-RU Studio.
#
# На основном ПК владельца (8 ГБ) JDK и Android SDK не ставятся, поэтому helper.dex
# собирается в облаке (GitHub Actions, workflow build-helper-dex.yml) и коммитится в репозиторий
# по пути src/bz3x_studio/installer/helper.dex. Этот скрипт — ровно то, что выполняет CI;
# его же можно запустить на любой машине, где есть javac (JDK 17) и d8 (Android build-tools).
#
# Итог: helper.dex содержит ТОЛЬКО классы ru/bz3x/installer/*, ни одного android.*.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
out="$here/build"
dest="${1:-$here/../src/bz3x_studio/installer/helper.dex}"

rm -rf "$out"
mkdir -p "$out/classes"

echo "== javac (заглушки android.* + Main.java) =="
# Компиляция против собственных заглушек: настоящий android.jar не нужен.
find "$here/stubs" "$here/src" -name '*.java' > "$out/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -d "$out/classes" @"$out/sources.txt"

echo "== d8 (в dex только ru/bz3x/installer/*) =="
# android.* остаются на --classpath как ссылки, в dex не кладутся.
mapfile -t appclasses < <(cd "$out/classes" && find ru -name '*.class' | sort)
if [ "${#appclasses[@]}" -eq 0 ]; then
    echo "ОШИБКА: не найдены скомпилированные классы ru/bz3x/installer/*" >&2
    exit 1
fi
( cd "$out/classes" && d8 --min-api 30 --classpath "$out/classes" --output "$out" "${appclasses[@]}" )

mkdir -p "$(dirname "$dest")"
cp "$out/classes.dex" "$dest"
echo "helper.dex: $(wc -c < "$dest") байт -> $dest"

echo "== проверка: в helper.dex нет классов android.* =="
if command -v dexdump >/dev/null 2>&1; then
    if dexdump "$dest" 2>/dev/null | grep -q 'Class descriptor.*Landroid/'; then
        echo "ОШИБКА: helper.dex содержит классы android.*" >&2
        exit 1
    fi
    echo "dexdump: классов android.* в dex нет."
else
    echo "dexdump недоступен — проверку класса делает тест twin/CI."
fi
echo "Готово."
