"""Запуск bZ3X-RU Studio из папки переноса. Кнопки зовут его так:

    runtime/<платформа>/python/python -I -X utf8 bz3x-ru-studio/scripts/bz3x_boot.py <команда>

Ключ -I отключает переменные окружения Python и пользовательские site-packages,
поэтому код и библиотеки берутся только из папки переноса. Перед запуском код
сверяется с runtime/code-manifest.json: изменённый или недописанный файл
останавливает программу до связи с машиной.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path


def _say(text: str) -> None:
    try:
        sys.stdout.write(text + "\n")
        sys.stdout.flush()
    except (OSError, ValueError):
        return


MIN_PYTHON = (3, 11)


def main() -> int:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            reconfigure(encoding="utf-8", errors="replace")
    if sys.version_info < MIN_PYTHON:
        # Проверка до импорта программы: её код использует синтаксис 3.11 и упал бы непонятной ошибкой.
        found = ".".join(str(part) for part in sys.version_info[:3])
        _say(
            f"ОШИБКА: нужен Python {MIN_PYTHON[0]}.{MIN_PYTHON[1]} или новее, а запущен {found} "
            f"({sys.executable}). Кнопки берут Python из папки runtime: скопируйте папку переноса заново."
        )
        return 1
    project = Path(__file__).resolve().parents[1]
    bundle_root = project.parent
    src = project / "src"
    sys.path.insert(0, str(src))
    os.environ["BZ3X_BUNDLE"] = str(bundle_root)
    try:
        from bz3x_studio.bundle import find_bundle, verify_code
    except ImportError as exc:
        _say(f"ОШИБКА: код программы не найден в {src} ({exc}). Скопируйте папку заново.")
        return 1
    bundle = find_bundle()
    if not bundle.site_dir.is_dir():
        _say(
            f"ОШИБКА: нет библиотек {bundle.site_dir}. Папка переноса неполная: "
            "скопируйте её заново (MISSING_ASSETS.md, пункт 3)."
        )
        return 1
    sys.path.insert(1, str(bundle.site_dir))
    problems = verify_code(bundle)
    if problems:
        shown = "; ".join(problems[:5])
        more = f" и ещё {len(problems) - 5}" if len(problems) > 5 else ""
        _say(
            f"ОШИБКА: файлы программы не совпадают с манифестом: {shown}{more}. "
            "Скопируйте папку переноса заново: изменённой программой работать с машиной нельзя."
        )
        return 1
    from bz3x_studio.cli import main as cli_main

    return cli_main(sys.argv[1:])


if __name__ == "__main__":
    sys.exit(main())
