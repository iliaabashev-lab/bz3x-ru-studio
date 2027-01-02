#!/usr/bin/env python3
"""Ударения офлайн-голоса: вписывает слова из stress.txt в ru_dict, словарь eSpeak внутри голоса Piper.

Незнакомому слову eSpeak ставит ударение наугад: «у́же», «зерка́ла», «за́ряд». Правила голоса менять нельзя, а запись в словаре
главнее догадки. Запускается из fetch.sh после распаковки голоса: python3 stress.py <папка espeak-ng-data>/ru_dict.

Файл: число корзин (1024), смещение правил, корзины, правила. Корзина: записи [длина][байты слова | 0x40 сжато | 0x80 без фонем]
[слово][признаки], в конце ноль. Слово упаковано по 6 бит, номер корзины считается по нему и остатку исходных байтов. Ударение
на N-й слог это признак 0x40+N. Побеждает первая запись, поэтому свои идут в начало корзины. Перед записью на диск результат
разбирается заново; не сошлось: файл остаётся прежним, голос работает, в журнале сборки предупреждение.
"""
import os
import re
import struct
import sys

VOWELS = "аеёиоуыэюя"
# Частые пары букв, как в tr_languages.c (pairs_ru), номер пары + 0x23 занимает один знак вместо двух.
PAIRS = (
    0x010C, 0x010E, 0x0113, 0x0301, 0x030F, 0x060E, 0x0611, 0x0903, 0x0B01, 0x0B0F, 0x0C01, 0x0C09, 0x0E01, 0x0E06, 0x0E09, 0x0E0E, 0x0E0F, 0x0E1C,
    0x0F03, 0x0F11, 0x0F12, 0x100F, 0x1011, 0x1101, 0x1106, 0x1109, 0x110F, 0x1213, 0x1220,
)


def words(path):
    """[(слово, номер ударного слога)] из stress.txt: «зеркала́» -> («зеркала», 3)."""
    out = []
    for line in open(path, encoding="utf-8"):
        for w in line.split("#")[0].split():
            head, mark, tail = w.partition("\u0301")
            if not mark or "\u0301" in tail or not head or head[-1] not in VOWELS or not re.fullmatch("[а-яё]+", head + tail):
                raise ValueError(f"stress.txt: непонятное ударение «{w}»")
            out.append((head + tail, sum(c in VOWELS for c in head)))
    return out


def packed(word, pairs):
    codes = [ord(c) - 0x42F for c in word]
    if any(not 0 < c < 0x23 for c in codes):
        raise ValueError(f"не русское слово «{word}»")
    out, acc, bits, i = bytearray(), 0, 0, 0
    while i < len(codes):
        c = codes[i]
        i += 1
        two = c + ((codes[i] if i < len(codes) else 0) << 8)
        if two in pairs:
            c = pairs.index(two) + 0x23
            i += 1
        acc = (acc << 6) + c
        bits += 6
        if bits >= 8:
            bits -= 8
            out.append(acc >> bits & 255)
            acc &= (1 << bits) - 1
    if bits:
        out.append(acc << (8 - bits) & 255)
    return bytes(out)


def bucket(word, code):
    x = n = 0
    for c in code + word.encode()[len(code):]:
        if c == 0:
            break
        x = x * 8 + c
        x = (x & 0x3FF) ^ (x >> 8)
        n += 1
    return (x + n) & 0x3FF


def parse(data):
    count, rules = struct.unpack_from("<ii", data)
    if count != 1024 or not 8 < rules < len(data):
        raise ValueError("у словаря другой формат")
    at, out = 8, []
    for _ in range(count):
        entries = []
        while data[at]:
            entries.append(data[at:at + data[at]])
            at += data[at]
        at += 1
        out.append(entries)
    if at != rules:
        raise ValueError("корзины не сходятся с началом правил")
    return out, data[rules:]


def find(buckets, word, pairs):
    """Признаки первой подходящей записи или None."""
    code = packed(word, pairs)
    for e in buckets[bucket(word, code)]:
        if e[1] & 0x7F == len(code) | 0x40 and e[2:2 + len(code)] == code:
            return e[1] & 0x80, e[2 + len(code):]
    return None


def patch(data, stresses, pairs):
    buckets, rules = parse(data)
    added = 0
    for word, n in stresses:
        have = find(buckets, word, pairs)
        if have and have[0] and have[1][:1] == bytes([0x40 + n]):
            continue
        code = packed(word, pairs)
        body = bytes([len(code) | 0xC0]) + code + bytes([0x40 + n])
        buckets[bucket(word, code)].insert(0, bytes([len(body) + 1]) + body)
        added += 1
    body = b"".join(b"".join(b) + b"\0" for b in buckets)
    out = struct.pack("<ii", 1024, 8 + len(body)) + body + rules
    again, tail = parse(out)
    got = {w: find(again, w, pairs) for w, _ in stresses}
    if tail != rules or any(not got[w] or not got[w][0] or got[w][1][:1] != bytes([0x40 + n]) for w, n in stresses):
        raise ValueError("записанное не читается обратно")
    return out, added


def main(path):
    stresses = words(os.path.join(os.path.dirname(os.path.abspath(__file__)), "stress.txt"))
    data = open(path, "rb").read()
    try:
        # Слова, которые в словаре есть всегда: по ним видно, что упаковка и корзины поняты верно.
        known = parse(data)[0]
        if any(find(known, w, PAIRS) is None for w in ("градуса", "багажник", "подогрев", "ионизатор", "стекло")):
            raise ValueError("знакомые слова не находятся")
        out, added = patch(data, stresses, PAIRS)
    except (ValueError, IndexError, struct.error) as e:
        print(f"::warning::ударения офлайн-голоса не вписаны: {e}")
        return 0
    with open(path, "wb") as f:
        f.write(out)
    print(f"ударения: слов {len(stresses)}, вписано {added}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
