"""Проверка helper.dex без Android SDK: перечислить ОПРЕДЕЛЁННЫЕ в dex классы.

Требование владельца — в helper.dex не должно быть вложено ни одного класса android.*
(ссылки на android.* в таблице типов остаются: код зовёт их рефлексией и наследует Stub,
это неизбежно; важно, что сами классы android.* в dex не упакованы). Разбирается секция
class_defs формата DEX: это именно определённые классы, а не ссылки.

Запуск: python verify_dex.py <путь к helper.dex>
Код выхода 0 — ни одного android.* класса; 1 — найден android.* или dex пуст/битый.
"""

from __future__ import annotations

import struct
import sys
from pathlib import Path

DEX_MAGIC = b"dex\n"


def _uleb128(data: bytes, offset: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        byte = data[offset]
        offset += 1
        result |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return result, offset
        shift += 7


def defined_classes(data: bytes) -> list[str]:
    """Дескрипторы классов из секции class_defs (Lпакет/Класс;)."""
    if data[:4] != DEX_MAGIC:
        raise ValueError("не DEX-файл (нет сигнатуры dex\\n)")
    string_ids_off = struct.unpack_from("<I", data, 0x3C)[0]
    type_ids_off = struct.unpack_from("<I", data, 0x44)[0]
    class_defs_size = struct.unpack_from("<I", data, 0x60)[0]
    class_defs_off = struct.unpack_from("<I", data, 0x64)[0]

    def string_at(index: int) -> str:
        off = struct.unpack_from("<I", data, string_ids_off + index * 4)[0]
        _, off = _uleb128(data, off)  # длина в кодовых единицах UTF-16, дальше MUTF-8 до \0
        end = data.index(b"\0", off)
        return data[off:end].decode("utf-8", "replace")

    def type_descriptor(type_index: int) -> str:
        string_index = struct.unpack_from("<I", data, type_ids_off + type_index * 4)[0]
        return string_at(string_index)

    classes = []
    for i in range(class_defs_size):
        class_idx = struct.unpack_from("<I", data, class_defs_off + i * 32)[0]
        classes.append(type_descriptor(class_idx))
    return classes


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("использование: python verify_dex.py <helper.dex>", file=sys.stderr)
        return 2
    path = Path(argv[1])
    data = path.read_bytes()
    classes = defined_classes(data)
    android = sorted(name for name in classes if name.startswith("Landroid/"))
    print(f"{path}: {len(data)} байт, определённых классов: {len(classes)}")
    for name in sorted(classes):
        print(f"  {name}")
    if not classes:
        print("ОШИБКА: в dex нет ни одного класса.", file=sys.stderr)
        return 1
    if android:
        print(f"ОШИБКА: в dex вложены классы android.*: {android}", file=sys.stderr)
        return 1
    print("OK: ни одного класса android.* в helper.dex не вложено.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
