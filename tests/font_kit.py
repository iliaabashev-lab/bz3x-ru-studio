"""Маленькие шрифты для тестов разбора cmap: только заголовок sfnt и таблица cmap."""

from __future__ import annotations

import struct
from collections.abc import Iterable
from typing import Literal

from bz3x_studio.introspector.fonts import RUSSIAN_CODEPOINTS

Container = Literal["ttf", "true", "otf", "ttc"]
_TAGS: dict[str, bytes] = {"ttf": b"\x00\x01\x00\x00", "true": b"true", "otf": b"OTTO"}


def _ranges(codes: Iterable[int]) -> list[tuple[int, int]]:
    ordered = sorted(set(codes))
    ranges: list[tuple[int, int]] = []
    for code in ordered:
        if ranges and ranges[-1][1] == code - 1:
            ranges[-1] = (ranges[-1][0], code)
        else:
            ranges.append((code, code))
    return ranges


def _format4(codes: Iterable[int]) -> bytes:
    segments = [*_ranges(codes), (0xFFFF, 0xFFFF)]
    count = len(segments)
    glyph = 1
    ends, starts, deltas = [], [], []
    for start, end in segments:
        ends.append(end)
        starts.append(start)
        deltas.append((glyph - start) & 0xFFFF if start != 0xFFFF else 1)
        glyph += end - start + 1
    body = struct.pack(f">{count}H", *ends) + b"\0\0"
    body += struct.pack(f">{count}H", *starts)
    body += struct.pack(f">{count}H", *deltas)
    body += struct.pack(f">{count}H", *([0] * count))
    length = 14 + len(body)
    return struct.pack(">7H", 4, length, 0, count * 2, 0, 0, 0) + body


def _format12(codes: Iterable[int]) -> bytes:
    groups = _ranges(codes)
    glyph = 1
    packed = b""
    for start, end in groups:
        packed += struct.pack(">III", start, end, glyph)
        glyph += end - start + 1
    return struct.pack(">HHIII", 12, 0, 16 + len(packed), 0, len(groups)) + packed


def tiny_font(
    codes: Iterable[int] = RUSSIAN_CODEPOINTS,
    *,
    container: Container = "ttf",
    fmt: Literal[4, 12] = 4,
) -> bytes:
    """Шрифт, в котором глифы есть ровно у codes (и латиницы A–Z для правдоподобия)."""
    wanted = {*codes, *range(0x41, 0x5B)}
    subtable = _format4(wanted) if fmt == 4 else _format12(wanted)
    encoding = 1 if fmt == 4 else 10
    cmap = struct.pack(">HHHHI", 0, 1, 3, encoding, 12) + subtable
    # Заголовок ttcf: подпись, версия, число шрифтов и массив смещений (по 4 байта): 16 байт.
    base = 16 if container == "ttc" else 0
    tag = _TAGS["ttf" if container == "ttc" else container]
    header = tag + struct.pack(">HHHH", 1, 16, 0, 0)
    record = b"cmap" + struct.pack(">III", 0, base + 12 + 16, len(cmap))
    sfnt = header + record + cmap
    if container == "ttc":
        return b"ttcf" + struct.pack(">II", 0x00010000, 1) + struct.pack(">I", base) + sfnt
    return sfnt
