#!/usr/bin/env python3
"""Слышит ли ударения сам eSpeak: python3 stress_heard.py <папка, где лежит espeak-ng-data>

Слова из stress.txt отдаются программе espeak-ng с тем же словарём, который читает голос в машине. В транскрипции знак
ударения стоит перед ударным слогом: гласных до него должно быть на одну меньше номера слога. Программа не той версии и
папку не читает: предупреждение, сборка идёт дальше. Читает, но ударения не те: ошибка.
"""
import os
import re
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.dont_write_bytecode = True
import stress  # noqa: E402

VOWEL = re.compile("[aeiouyæøœɐɑɒɔəɘɛɜɞɤɨɪɯɵʉʊʌʏ]")
ENOUGH = 0.97


def main(folder):
    words = stress.words(os.path.join(os.path.dirname(os.path.abspath(__file__)), "stress.txt"))
    run = subprocess.run(["espeak-ng", "--path=" + folder, "-v", "ru", "-q", "--ipa"], input="\n\n".join(w for w, _ in words) + "\n",
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, encoding="utf-8", timeout=300)
    heard = [x.strip() for x in run.stdout.splitlines() if x.strip()]
    if run.returncode or len(heard) != len(words):
        print(f"::warning::ударения не проверены: код {run.returncode}, слов {len(words)}, ответов {len(heard)}: {run.stderr.strip()[:200]}")
        return 0
    wrong = [(w, n, h) for (w, n), h in zip(words, heard) if "ˈ" in h and len(VOWEL.findall(h.split("ˈ")[0])) != n - 1 or "ˈ" not in h and sum(c in stress.VOWELS for c in w) > 1]
    share = 1 - len(wrong) / len(words)
    print(f"eSpeak ставит ударение верно: {len(words) - len(wrong)} из {len(words)} ({share:.1%})")
    for w, n, h in wrong[:25]:
        print(f"  {w}: нужен слог {n}, слышно {h}")
    if share < ENOUGH:
        print("::error::eSpeak не берёт ударения из словаря")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
