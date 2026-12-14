"""Запуск внешних программ: тайм-аут срабатывает, даже если трубу держит потомок."""

from __future__ import annotations

import subprocess
import sys
import time

import pytest

from bz3x_studio import proc

# Потомок наследует трубы вывода и живёт дольше родителя, как сервер adb,
# запущенный командой `adb shell`.
GRANDCHILD = (
    "import subprocess, sys, time; "
    "subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(20)'], "
    "stdout=sys.stdout, stderr=sys.stderr); "
    "print('started', flush=True); time.sleep(60)"
)


def test_output_and_code() -> None:
    # -X utf8: в CI Windows без него дочерний Python пишет в трубу в cp1252.
    code = "print('привет'); raise SystemExit(3)"
    done = proc.run_bounded([sys.executable, "-X", "utf8", "-c", code], 30)
    assert done.returncode == 3
    assert done.stdout.strip() == "привет"


def test_stdin_is_not_the_keyboard() -> None:
    done = proc.run_bounded([sys.executable, "-c", "import sys; print(repr(sys.stdin.read()))"], 30)
    assert done.stdout.strip() == "''", "Enter оператора не уходит во внешнюю программу"


def test_timeout_does_not_hang_when_grandchild_holds_pipe(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(proc, "DRAIN_AFTER_KILL_S", 1.0)
    start = time.monotonic()
    with pytest.raises(subprocess.TimeoutExpired):
        proc.run_bounded([sys.executable, "-c", GRANDCHILD], 2)
    assert time.monotonic() - start < 10, "после тайм-аута программа не ждёт потомка"
