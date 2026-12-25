"""Проверка драйвера отладки USB на Windows: разбор ответа PowerShell и подсказка оператору."""

from __future__ import annotations

import sys
from collections.abc import Sequence
from pathlib import Path

import pytest

from bz3x_studio.car.usb_driver import (
    DRIVER_INF,
    AdbInterface,
    adapter_hint,
    adb_interfaces,
    driver_hint,
    parse_interfaces,
)
from bz3x_studio.twin.runner import CommandResult

NO_DRIVER = (
    '{"Name":"ADB Interface","PNPDeviceID":"USB\\\\VID_05C6&PID_901D&MI_01\\\\6&1",'
    '"ConfigManagerErrorCode":28}'
)


def test_parse_single_object_list_and_empty() -> None:
    one = parse_interfaces(NO_DRIVER)
    assert one == [AdbInterface("ADB Interface", "USB\\VID_05C6&PID_901D&MI_01\\6&1", 28)]
    assert not one[0].working
    many = parse_interfaces(f"[{NO_DRIVER}, " + '{"Name":null,"ConfigManagerErrorCode":0}]')
    assert [item.working for item in many] == [False, True]
    assert many[1].name == "ADB Interface"
    assert parse_interfaces("") == []
    assert parse_interfaces("[]") == []


def test_hint_points_to_driver_folder(tmp_path: Path) -> None:
    broken = parse_interfaces(NO_DRIVER)
    assert driver_hint(None, tmp_path) is None, "не Windows или запрос не удался: молчим"
    assert driver_hint([], tmp_path) is None, "Windows машину не видит: дело не в драйвере"
    assert driver_hint([AdbInterface("ADB Interface", "x", 0)], tmp_path) is None
    without = driver_hint(broken, tmp_path)
    assert without is not None
    assert "код 28" in without
    assert "Автоматический поиск" in without
    (tmp_path / DRIVER_INF).write_text("[Version]\n", encoding="utf-8")
    with_driver = driver_hint(broken, tmp_path)
    assert with_driver is not None
    assert str(tmp_path) in with_driver
    assert "Android ADB Interface" in with_driver


def test_adapter_hint_tells_driver_from_cable(monkeypatch: pytest.MonkeyPatch) -> None:
    answer = {"text": "[]"}

    def windows(argv: Sequence[str], timeout: float) -> CommandResult:
        return CommandResult(tuple(argv), 0, answer["text"], "")

    monkeypatch.setattr(sys, "platform", "win32")
    nothing = adapter_hint(windows)
    assert nothing is not None
    assert "другой порт USB" in nothing
    answer["text"] = (
        '{"Name":"FT232R USB UART","PNPDeviceID":"USB\\\\VID_0403&PID_6001\\\\A50285BI",'
        '"ConfigManagerErrorCode":28}'
    )
    seen = adapter_hint(windows)
    assert seen is not None
    assert "VID_0403&PID_6001, код 28" in seen
    assert "A50285BI" not in seen
    assert "ДРАЙВЕРЫ.cmd" in seen
    monkeypatch.setattr(sys, "platform", "linux")
    assert adapter_hint(windows) is None


def test_query_failure_is_not_an_error(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(sys, "platform", "win32")

    def broken(argv: Sequence[str], timeout: float) -> CommandResult:
        return CommandResult(tuple(argv), 1, "", "Get-CimInstance: access denied")

    def garbage(argv: Sequence[str], timeout: float) -> CommandResult:
        return CommandResult(tuple(argv), 0, "not json", "")

    def missing(argv: Sequence[str], timeout: float) -> CommandResult:
        raise FileNotFoundError(argv[0])

    assert adb_interfaces(broken) is None
    assert adb_interfaces(garbage) is None
    assert adb_interfaces(missing) is None
    monkeypatch.setattr(sys, "platform", "linux")
    assert adb_interfaces(broken) is None, "не Windows: запроса нет"
