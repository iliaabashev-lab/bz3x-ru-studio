from __future__ import annotations

import subprocess
from collections.abc import Sequence
from pathlib import Path

import pytest

from bz3x_studio.twin.runner import AdbRunner, CommandResult, TwinCommandError


class Boot:
    """Эмулятор, который отвечает на опрос загрузки по сценарию."""

    def __init__(self, answers: list[str | None]) -> None:
        self.answers = answers
        self.now = 0.0
        self.polls = 0

    def __call__(self, argv: Sequence[str], timeout: float) -> CommandResult:
        assert "wait-for-device" not in argv
        assert timeout <= 15
        answer = self.answers[min(self.polls, len(self.answers) - 1)]
        self.polls += 1
        if answer is None:
            raise subprocess.TimeoutExpired(list(argv), timeout)
        if answer == "offline":
            return CommandResult(tuple(argv), 1, "", "error: device 'emulator-5554' not found")
        return CommandResult(tuple(argv), 0, answer + "\n", "")

    def sleep(self, seconds: float) -> None:
        self.now += seconds

    def clock(self) -> float:
        return self.now


def _runner(boot: Boot) -> AdbRunner:
    return AdbRunner(Path("adb"), server_port=5038, serial="emulator-5554", executor=boot)


def test_boot_completes_after_device_appears() -> None:
    boot = Boot(["offline", None, "", "0", "1"])
    _runner(boot).wait_for_boot(timeout_s=60, poll_s=5, sleep=boot.sleep, clock=boot.clock)
    # «1» должна прийти три опроса подряд: AAOS 11 перезапускает adbd сразу после загрузки.
    assert boot.polls == 7
    assert boot.now == pytest.approx(30)


def test_adbd_restart_after_boot_resets_the_count() -> None:
    boot = Boot(["1", "offline", "1", "1", "1"])
    _runner(boot).wait_for_boot(timeout_s=60, poll_s=5, sleep=boot.sleep, clock=boot.clock)
    assert boot.polls == 5


def test_dead_emulator_fails_fast() -> None:
    boot = Boot(["offline"])
    with pytest.raises(TwinCommandError, match="завершился"):
        _runner(boot).wait_for_boot(
            timeout_s=900, alive=lambda: False, sleep=boot.sleep, clock=boot.clock
        )
    assert boot.polls == 0


def test_boot_timeout() -> None:
    boot = Boot(["0"])
    with pytest.raises(TwinCommandError, match="не загрузился за 30 с"):
        _runner(boot).wait_for_boot(timeout_s=30, poll_s=10, sleep=boot.sleep, clock=boot.clock)
    assert boot.now == pytest.approx(30)
