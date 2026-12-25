"""Кнопка ОТКАТ: всё, что программа записала в машину, возвращается одним нажатием.

Через ELS27 (autopilot --undo) и по одному кабелю USB (run --undo). После отката машина
совпадает с машиной до визита: настройки, пакеты по пользователям, клавиатуры.
"""

from __future__ import annotations

import copy
from pathlib import Path

import pytest

from bz3x_studio.cli import main
from bz3x_studio.registry import VehicleRegistry
from tests.conftest import VIN_A
from tests.fake_car import FakeCar
from tests.obd.fake_els27 import FakeELS27, HeadUnit
from tests.test_cli_autopilot import autopilot, plug
from tests.visit_kit import answers, attach, last_report, visit_statuses


def state(car: FakeCar) -> tuple[object, ...]:
    """То, что визит меняет в машине: настройки, пакеты, клавиатуры, оверлеи, свойства."""
    packages = {
        name: {user: copy.deepcopy(item) for user, item in package.users.items()}
        for name, package in car.packages.items()
    }
    return (dict(car.settings), packages, car.imes, dict(car.overlays), car._all_props())


def visited(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> tuple[FakeCar, FakeELS27, tuple[object, ...]]:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    before = state(car)
    assert autopilot(tmp_path) == 0
    assert state(car) != before, "визит ничего не записал: тест ничего не проверит"
    return car, fake, before


def test_autopilot_undo_returns_car_to_state_before_visit(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    car, _fake, before = visited(monkeypatch, tmp_path)
    capsys.readouterr()
    reboots = car.log.count(("reboot",))
    assert autopilot(tmp_path, "--undo") == 0
    report = last_report(bundle)
    assert "hide-packages" not in capsys.readouterr().out
    assert "Режим: откат всего, что программа записала в машину." in report
    assert "Что вернётся, новое первым:" in report
    assert "ИТОГ: машина возвращена в состояние до программы." in report
    assert "Перезагрузка: выполнена, магнитола загрузилась, на экране водитель." in report
    assert state(car) == before
    assert car.log.count(("reboot",)) == reboots + 1
    # Визит закрыт раньше, его запись в реестре не переписывается.
    assert visit_statuses(bundle) == ["completed"]


def test_second_undo_has_nothing_to_do(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car, _fake, before = visited(monkeypatch, tmp_path)
    assert autopilot(tmp_path, "--undo") == 0
    reboots = car.log.count(("reboot",))
    assert autopilot(tmp_path, "--undo") == 0
    assert "Откатывать нечего" in last_report(bundle)
    assert car.log.count(("reboot",)) == reboots
    assert state(car) == before


def test_undo_dry_run_changes_nothing(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car, _fake, _before = visited(monkeypatch, tmp_path)
    after_visit = state(car)
    assert autopilot(tmp_path, "--undo", "--dry-run") == 0
    report = last_report(bundle)
    assert "(сухой прогон, в машину ничего не записано)" in report
    assert "вернуть шагов" in report
    assert state(car) == after_visit


def test_undo_on_other_firmware_touches_nothing(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car, _fake, _before = visited(monkeypatch, tmp_path)
    car.fingerprint = car.fingerprint.replace("release-keys", "ota-keys")
    after_visit = state(car)
    assert autopilot(tmp_path, "--undo", "--non-interactive") == 2
    assert "ПО магнитолы сменилось после записи программы" in last_report(bundle)
    assert state(car) == after_visit


def test_run_undo_over_usb_only(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Кнопка 3 с --undo: тот же откат без ELS27, когда USB-отладка уже включена."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    before = state(car)
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 0
    assert state(car) != before
    assert main(["run", "--undo", "--yes"]) == 0
    assert "ИТОГ: машина возвращена в состояние до программы." in last_report(bundle)
    assert state(car) == before


def test_unit_without_any_serial_is_written_and_undone(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """ro.serialno в прошивке может быть пустым: визит, повтор и откат идут, в реестре пусто."""
    car = FakeCar.android14(vin=VIN_A)
    car.serial = ""
    attach(monkeypatch, car)
    plug(monkeypatch, FakeELS27(HeadUnit(vin=VIN_A)))
    before = state(car)
    assert autopilot(tmp_path) == 0
    assert "Серийный номер магнитолы не прочитан" in last_report(bundle)
    with VehicleRegistry.open(bundle / "registry.sqlite3") as registry:
        assert registry.list_vehicles()[0].device_serial is None
    reboots = car.log.count(("reboot",))
    assert autopilot(tmp_path) == 0, "повторное нажатие ничего не пишет"
    assert car.log.count(("reboot",)) == reboots
    assert autopilot(tmp_path, "--undo") == 0
    assert "ИТОГ: машина возвращена в состояние до программы." in last_report(bundle)
    assert state(car) == before
