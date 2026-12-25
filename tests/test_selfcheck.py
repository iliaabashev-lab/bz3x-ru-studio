"""Кнопка САМОПРОВЕРКА: без машины и сети, понятный итог, в машину и порты ничего не уходит."""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

from bz3x_studio import cli_obd, cli_selfcheck
from bz3x_studio.apps.catalog import add_app, load_catalog
from bz3x_studio.bundle import find_bundle
from bz3x_studio.car import windows_drivers
from bz3x_studio.car.connect import AdbDevice, CarConnectError
from bz3x_studio.cli import main
from bz3x_studio.cli_visit import asset_check
from bz3x_studio.obd.power import LaptopPower
from tests.apk_builder import assistant_apk
from tests.conftest import fake_helper_dex
from tests.driver_files import lay_out


class Link:
    """adb из папки переноса: запустился, устройств нет."""

    broken = False
    stopped = 0

    def __init__(self, *_: object, **__: object) -> None: ...

    def start(self) -> None:
        if self.broken:
            raise CarConnectError("adb не запустился: порт занят")

    def devices(self) -> list[AdbDevice]:
        return []

    def stop(self) -> None:
        type(self).stopped += 1


@pytest.fixture
def ready(bundle: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    adb = find_bundle().adb
    adb.parent.mkdir(parents=True)
    adb.write_bytes(b"adb")
    monkeypatch.setattr(cli_selfcheck, "CarLink", Link)
    monkeypatch.setattr(Link, "broken", False)
    monkeypatch.setattr(Link, "stopped", 0)
    monkeypatch.setattr(cli_selfcheck, "foreign_adb", lambda: None)
    monkeypatch.setattr(cli_obd, "PORTS", lambda: ["COM7"])
    monkeypatch.setattr(cli_obd, "LAPTOP", lambda: LaptopPower(90, True))
    # helper.dex собирается в облаке и в дерево не коммитится: тестам даём готовую заглушку dex.
    monkeypatch.setattr(cli_selfcheck, "helper_dex_or_none", fake_helper_dex)

    def forbidden(_port: str) -> None:
        pytest.fail("самопроверка не открывает порт")

    monkeypatch.setattr(cli_obd, "TRANSPORT", forbidden)
    root = find_bundle().root
    lay_out(root)
    return root


def test_ready_laptop(ready: Path, capsys: pytest.CaptureFixture[str]) -> None:
    capsys.readouterr()
    assert main(["selfcheck"]) == 0
    out = capsys.readouterr().out
    assert "СТОП:" not in out
    assert "1003 → 3101AE65" in out
    assert "ИТОГ: ноутбук готов к выезду" in out
    assert Link.stopped == 1, "свой сервер adb закрыт"


def test_broken_app_file_stops(ready: Path, capsys: pytest.CaptureFixture[str]) -> None:
    apk = next((ready / "offline_repo").rglob("*.apk"))
    apk.write_bytes(apk.read_bytes()[:-1])
    assert main(["selfcheck"]) == 2
    assert "ИТОГ: НЕ ГОТОВО" in capsys.readouterr().out


def test_assistant_without_translation_stops(
    ready: Path, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    """Той 1.0.10 ставится и отвечает, но экран магнитолы не переводит."""
    old = tmp_path / "old.apk"
    old.write_bytes(assistant_apk(4, dictionary=False))
    repo = ready / "offline_repo"
    add_app(repo, old, assistant=True)
    assert main(["selfcheck"]) == 2
    assert "не переводит экран" in capsys.readouterr().out
    lines, good = asset_check(repo, load_catalog(repo))
    assert any("не переводит экран" in line for line in lines), "визит тоже говорит об этом"
    assert good.assistant is not None, "но ставит: голос и команды работают"


def test_missing_helper_dex_stops(
    ready: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    """Без helper.dex установка приложений невозможна: самопроверка даёт СТОП и НЕ ГОТОВО."""
    monkeypatch.setattr(cli_selfcheck, "helper_dex_or_none", lambda: None)
    assert main(["selfcheck"]) == 2
    out = capsys.readouterr().out
    assert "Нет helper.dex" in out
    assert "ИТОГ: НЕ ГОТОВО" in out


def test_adb_that_does_not_start_stops(
    ready: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(Link, "broken", True)
    assert main(["selfcheck"]) == 2
    assert "adb не запустился" in capsys.readouterr().out


def test_missing_adapter_is_only_a_note(
    ready: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(cli_obd, "PORTS", list)
    assert main(["selfcheck"]) == 0
    out = capsys.readouterr().out
    assert "Последовательных портов нет" in out
    assert "только у машины, это нормально" in out


def test_wrong_driver_package_in_the_folder_stops(
    ready: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(windows_drivers, "driver_store", lambda: ready / "no-store")
    inf = ready / "drivers" / "ftdi" / "ftdibus.inf"
    inf.write_text("USB\\VID_0403&PID_7001\n", encoding="ascii")
    monkeypatch.setattr(cli_selfcheck, "CHECKS", (cli_selfcheck._drivers,))
    monkeypatch.setattr(sys, "platform", "win32")
    assert main(["selfcheck"]) == 2
    assert "нет нужных драйверов: адаптер ELS27 (чип FTDI)" in capsys.readouterr().out


def test_launchers_call_selfcheck() -> None:
    folder = Path(__file__).resolve().parents[1] / "scripts" / "launchers"
    cmd = (folder / "САМОПРОВЕРКА.cmd").read_bytes()
    assert b'bz3x_boot.py" selfcheck' in cmd
    assert cmd.isascii()
    unix = (folder / "САМОПРОВЕРКА.command").read_bytes()
    assert b'bz3x.sh" selfcheck' in unix
    assert b"\r" not in unix


def test_stale_instruction_in_root_stops(ready: Path, capsys: pytest.CaptureFixture[str]) -> None:
    """В корне осталась старая инструкция: оператор пошёл бы прежним путём."""
    docs = ready / "bz3x-ru-studio" / "docs"
    docs.mkdir(parents=True)
    (docs / "VISIT.txt").write_bytes("Один\nДва\n".encode())
    copy = ready / "ИНСТРУКЦИЯ-НА-ВИЗИТ.txt"
    copy.write_bytes("Один\r\nДва\r\n".encode())
    assert main(["selfcheck"]) == 0
    assert "свежие (1)" in capsys.readouterr().out
    copy.write_bytes("Начните с прошивки\r\n".encode())
    assert main(["selfcheck"]) == 2
    assert "ИНСТРУКЦИЯ-НА-ВИЗИТ.txt" in capsys.readouterr().out
