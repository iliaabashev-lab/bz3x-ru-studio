"""DEX-помощник установки APK (`helper.dex`) и путь к нему.

На сборке `user`/`release-keys` команда `pm install-*` из adb shell отклоняется, поэтому
APK ставятся программным путём — сессией `PackageInstaller`, которую запускает маленький
DEX-помощник через `app_process64`. Исходник помощника и скрипт сборки лежат в
`android-installer/`; готовый `helper.dex` (javac + d8 под API 30, без AndroidX и ресурсов)
собирается в облаке (на основном ПК 8 ГБ ОЗУ и нет JDK/Android SDK) и кладётся рядом с этим
модулем, чтобы утилита работала на Windows офлайн без компиляции на лету.
"""

from __future__ import annotations

from pathlib import Path

HELPER_DEX_NAME = "helper.dex"


def helper_dex_path() -> Path:
    """Путь к helper.dex рядом с этим модулем (может ещё не существовать в папке разработчика)."""
    return Path(__file__).resolve().parent / HELPER_DEX_NAME


def helper_dex_or_none() -> Path | None:
    """helper.dex, если он собран и лежит на месте, иначе None (установка будет недоступна)."""
    path = helper_dex_path()
    return path if path.is_file() and path.stat().st_size > 0 else None
