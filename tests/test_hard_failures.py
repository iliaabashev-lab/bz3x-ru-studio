"""Жёсткие отказы: обрыв связи на каждой команде визита и отката, отказ бэкапа, два окна.

Полный перебор команд занимает минуты, поэтому обычный прогон берёт каждую STEP-ю команду
(начало у двух профилей разное). Все до одной: BZ3X_EVERY_CUT=1.
"""

from __future__ import annotations

import copy
import os
import shutil
from collections.abc import Callable
from pathlib import Path

import pytest

from bz3x_studio import cli, cli_autopilot, cli_obd
from bz3x_studio.backup import factory
from bz3x_studio.bundle import find_bundle
from bz3x_studio.car.connect import CarConnectError, only_one_window
from bz3x_studio.cli import main
from bz3x_studio.obd.power import LaptopPower
from bz3x_studio.paths import ENV_DATA_ROOT
from tests.apk_builder import ASSISTANT
from tests.conftest import VIN_A
from tests.fake_car import FakeCar
from tests.obd.fake_els27 import FakeELS27, HeadUnit
from tests.test_cli_autopilot import autopilot, plug
from tests.test_stress import (
    PROFILES,
    RUSSIAN,
    assert_complete,
    installed,
    make_car,
    press,
)
from tests.test_undo import state
from tests.visit_kit import DRIVER, attach, last_report

STEP = 1 if os.environ.get("BZ3X_EVERY_CUT") else 23


def undo(*extra: str) -> int:
    return main(["run", "--undo", "--yes", *extra])


def reconnect(car: FakeCar) -> None:
    car.lose_link_at = None
    car.link_lost = False


def fresh_home(source: Path, tmp_path: Path, name: str, monkeypatch: pytest.MonkeyPatch) -> Path:
    home = tmp_path / name
    shutil.copytree(source, home)
    monkeypatch.setenv(ENV_DATA_ROOT, str(home))
    return home


@pytest.mark.parametrize("profile", PROFILES)
def test_link_lost_at_any_command_of_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Кабель выдернут перед командой номер N: повтор доводит визит, ОТКАТ возвращает всё."""
    clean = tmp_path / "clean"
    shutil.copytree(bundle, clean)
    whole = make_car(profile)
    attach(monkeypatch, whole)
    assert press(tmp_path) == 0
    bad: list[str] = []
    for cut in range(PROFILES.index(profile) * 11, len(whole.log), STEP):
        home = fresh_home(clean, tmp_path, "cut", monkeypatch)
        car = make_car(profile)
        before = state(car)
        attach(monkeypatch, car)
        car.lose_link_at = cut
        first = press(tmp_path)
        reconnect(car)
        second = press(tmp_path)
        where = f"{cut}: {' '.join(whole.log[cut])}"
        if first not in (0, 2) or second != 0:
            bad.append(f"{where}: коды {first}, {second}")
        else:
            try:
                assert_complete(car, profile)
            except AssertionError as exc:
                bad.append(f"{where}: {exc}")
        if undo() != 0 or state(car) != before:
            bad.append(f"{where}: ОТКАТ не вернул исходное состояние")
        shutil.rmtree(home)
    assert not bad, "\n".join(bad)


@pytest.mark.parametrize("profile", PROFILES)
def test_link_lost_at_any_command_of_undo(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Кабель выдернут посреди отката: повтор продолжает с того же шага до исходного."""
    visited = make_car(profile)
    before = state(visited)
    attach(monkeypatch, visited)
    assert press(tmp_path) == 0
    done = tmp_path / "done"
    shutil.copytree(bundle, done)
    whole = copy.deepcopy(visited)
    whole.log.clear()
    attach(monkeypatch, whole)
    assert undo() == 0
    assert state(whole) == before
    bad: list[str] = []
    for cut in range(PROFILES.index(profile) * 5, len(whole.log), STEP):
        home = fresh_home(done, tmp_path, "cut", monkeypatch)
        car = copy.deepcopy(visited)
        car.log.clear()
        attach(monkeypatch, car)
        car.lose_link_at = cut
        first = undo()
        reconnect(car)
        second = undo()
        # Код 1: всё возвращено, но после перезагрузки связь пропала и проверка не закончена.
        language = car.config_locale == whole.config_locale
        if first not in (0, 1, 2) or second != 0 or state(car) != before or not language:
            bad.append(
                f"{cut}: {' '.join(whole.log[cut])}: коды {first}, {second}, "
                f"язык на экране {car.config_locale}"
            )
        shutil.rmtree(home)
    assert not bad, "\n".join(bad)


def refuse_required(car: FakeCar, _: pytest.MonkeyPatch) -> None:
    car.fail[f"settings --user {DRIVER} list secure"] = "java.lang.SecurityException: denied"


def empty_required(car: FakeCar, _: pytest.MonkeyPatch) -> None:
    del car.settings[("global", None, "device_provisioned")]


def lying_disk(_: FakeCar, monkeypatch: pytest.MonkeyPatch) -> None:
    """Диск ноутбука принял запись, а прочиталось другое."""
    honest = factory._write_atomic

    def write(path: Path, data: bytes) -> None:
        honest(path, data[:-1] if path.name == "settings_global.txt" else data)

    monkeypatch.setattr(factory, "_write_atomic", write)


def full_disk(_: FakeCar, monkeypatch: pytest.MonkeyPatch) -> None:
    def write(path: Path, data: bytes) -> None:
        raise OSError(28, "No space left on device", str(path))

    monkeypatch.setattr(factory, "_write_atomic", write)


@pytest.mark.parametrize("break_it", [refuse_required, empty_required, lying_disk, full_disk])
@pytest.mark.parametrize("profile", PROFILES)
def test_backup_not_confirmed_means_zero_changes(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    profile: str,
    break_it: Callable[[FakeCar, pytest.MonkeyPatch], None],
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    break_it(car, monkeypatch)
    before = state(car)
    assert press(tmp_path) == 2
    assert state(car) == before
    assert car.writes() == [], "без подтверждённого снимка в машину не записано ничего"
    assert not list(bundle.glob("vehicles/*/runs/*")), "журнал записи даже не начат"
    assert "ОСТАНОВКА" in last_report(bundle)


def test_undo_with_pulled_cable_waits_for_enter(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Автопилот --undo: обрыв посреди отката просит кабель и Enter, а не закрывается."""
    car = FakeCar.android14(vin=VIN_A)
    before = state(car)
    attach(monkeypatch, car)
    plug(monkeypatch, FakeELS27(HeadUnit(vin=VIN_A)))
    assert autopilot(tmp_path) == 0
    car.lose_link_before = f"pm unhide --user {DRIVER}"
    asked: list[str] = []

    def enter(text: str) -> str:
        asked.append(text)
        car.lose_link_before = None
        car.link_lost = False
        return ""

    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    monkeypatch.setattr(cli_autopilot, "PROMPT", enter)
    assert autopilot(tmp_path, "--undo") == 0
    assert asked, "программа не попросила вернуть кабель"
    assert state(car) == before


@pytest.mark.parametrize("profile", PROFILES)
def test_undo_returns_language_when_one_app_refuses(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Приложение не удаляется: остальное, включая язык, всё равно возвращается."""
    car = make_car(profile)
    before = state(car)
    attach(monkeypatch, car)
    assert press(tmp_path) == 0
    assert car.locale(DRIVER) == RUSSIAN
    car.fail["pm uninstall"] = "Failure [DELETE_FAILED_INTERNAL_ERROR]"
    assert undo() == 2
    assert car.locale(DRIVER) != RUSSIAN
    assert "Откат прерван" in last_report(bundle)
    car.fail.clear()
    assert undo() == 0
    assert state(car) == before


def test_second_window_is_refused(tmp_path: Path) -> None:
    lock = tmp_path / "car.lock"
    with (
        only_one_window(lock),
        pytest.raises(CarConnectError, match="в другом окне"),
        only_one_window(lock),
    ):
        pass
    with only_one_window(lock):
        pass


# --- безобидный шум не останавливает визит ------------------------------------------------


@pytest.mark.parametrize("profile", PROFILES)
def test_language_reset_by_head_unit_keeps_the_rest(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Магнитола при загрузке вернула китайский: откат только языка, Той и приложения на месте."""
    car = make_car(profile)
    attach(monkeypatch, car)
    honest = car.reboot

    def forgetful() -> object:
        result = honest()
        if car.boots == 1:
            car.settings[("system", DRIVER, "system_locales")] = "zh-CN"
            car.config_locale = "zh-CN"
        return result

    monkeypatch.setattr(car, "reboot", forgetful)
    assert press(tmp_path) == 1
    report = last_report(bundle)
    assert "Язык не закрепился" in report
    assert "НЕ СОХРАНИЛОСЬ" in report
    assert installed(car, ASSISTANT)
    assert "остаётся открытым" in report
    assert press(tmp_path) == 0
    assert_complete(car, profile)


def test_day_night_theme_and_renamed_launcher_are_not_failures(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    car.overlays["com.gac.theme.day"] = True
    car.processes.pop(car.launcher.split("/")[0])
    attach(monkeypatch, car)
    honest = car.reboot

    def evening() -> object:
        result = honest()
        car.overlays["com.gac.theme.day"] = False
        car.processes.pop(car.launcher.split("/")[0], None)
        return result

    monkeypatch.setattr(car, "reboot", evening)
    assert press(tmp_path) == 0
    assert "не от программы: наложение com.gac.theme.day" in last_report(bundle)


def test_phone_on_the_cable_is_not_touched(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    phone = FakeCar.android14()
    phone.cmd_services = tuple(name for name in phone.cmd_services if name != "car_service")
    phone.features = ("android.hardware.telephony",)
    attach(monkeypatch, phone)
    monkeypatch.setattr(cli, "_confirm", lambda _question, *, assume_yes: assume_yes)
    assert press(tmp_path) == 2
    assert "не похожее на магнитолу" in last_report(bundle)
    assert phone.writes() == []


# --- ELS27: ГУ отвечает не так гладко, как хотелось бы ------------------------------------


def test_head_unit_without_vin_is_not_a_dead_end(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """ГУ отвечает, но VIN не отдаёт (NRC 0x31): машина берётся из реестра, визит идёт."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A, refuse={"22F190": 0x31}))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path) == 0
    assert fake.unit.usb_enabled
    assert "VIN из документов совпал с Android" in last_report(bundle)


class SleepyUnit(HeadUnit):
    """Первые запросы будят ГУ, ответа на них нет."""

    asleep = 1

    def answer(self, request: bytes) -> bytes | None:
        if self.asleep:
            self.asleep -= 1
            return None
        return super().answer(request)


def test_sleepy_head_unit_gets_second_round(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    attach(monkeypatch, FakeCar.android14(vin=VIN_A))
    fake = FakeELS27(SleepyUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path) == 0
    assert fake.unit.usb_enabled


class LostAnswer(HeadUnit):
    """Отладку включило, а ответ на процедуру до адаптера не дошёл."""

    def answer(self, request: bytes) -> bytes | None:
        reply = super().answer(request)
        return None if request.hex().upper() == "3101AE65" else reply


def test_lost_answer_but_usb_works(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    attach(monkeypatch, FakeCar.android14(vin=VIN_A))
    fake = FakeELS27(LostAnswer(vin=VIN_A))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path) == 0
    assert fake.commands.count("3101AE65") == 1


def test_refused_procedure_then_menu_switch_continues(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """ГУ отказало в доступе, оператор включил отладку в меню: Enter ведёт дальше."""
    attach(monkeypatch, FakeCar.android14(vin=VIN_A))
    fake = FakeELS27(HeadUnit(vin=VIN_A, refuse={"3101AE65": 0x33}))
    plug(monkeypatch, fake)

    def menu(_text: str) -> str:
        fake.unit.usb_enabled = True
        return ""

    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    monkeypatch.setattr(cli_autopilot, "PROMPT", menu)
    assert autopilot(tmp_path) == 0
    assert fake.commands.count("3101AE65") == 1


def test_low_laptop_battery_waits_for_charger(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    attach(monkeypatch, FakeCar.android14(vin=VIN_A))
    plug(monkeypatch, FakeELS27(HeadUnit(vin=VIN_A)))
    states = iter([LaptopPower(20, False), LaptopPower(21, True)])
    monkeypatch.setattr(cli_obd, "LAPTOP", lambda: next(states))
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    monkeypatch.setattr(cli_autopilot, "PROMPT", lambda _text: "")
    assert autopilot(tmp_path) == 0


@pytest.mark.parametrize(
    ("typed", "expected"),
    [
        (["Да."], True),
        (["lf"], True),
        (["ytn"], False),
        (["lfk", "", "да"], True),
        ([""] * 5, False),
    ],
)
def test_typing_slip_is_not_a_refusal(
    monkeypatch: pytest.MonkeyPatch, typed: list[str], expected: bool
) -> None:
    replies = iter(typed)
    monkeypatch.setattr(cli, "ask", lambda _text: next(replies))
    monkeypatch.setattr("sys.stdin.isatty", lambda: True, raising=False)
    assert cli._confirm("Писать?", assume_yes=False) is expected


@pytest.mark.parametrize("profile", PROFILES)
def test_cable_lost_between_undo_and_reboot(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Всё возвращено, но до перезагрузки выпал кабель: второй ОТКАТ только перезагружает."""
    car = make_car(profile)
    before, factory = state(car), car.config_locale
    attach(monkeypatch, car)
    assert press(tmp_path) == 0
    assert car.config_locale == RUSSIAN
    car.lose_link_before = "reboot"
    assert undo() != 0
    car.lose_link_before = None
    reconnect(car)
    car.log.clear()
    assert undo() == 0
    assert "не хватает перезагрузки" in last_report(bundle)
    assert car.log.count(("reboot",)) == 1
    assert (state(car), car.config_locale) == (before, factory)
    assert undo() == 0
    assert "Откатывать нечего" in last_report(bundle)
    assert car.log.count(("reboot",)) == 1


def test_undo_does_not_need_the_catalog(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Каталог приложений испортился после визита: машину всё равно можно вернуть."""
    car = make_car("android11")
    before, factory = state(car), car.config_locale
    attach(monkeypatch, car)
    assert press(tmp_path) == 0
    (find_bundle().offline_repo / "apps" / "catalog.json").write_text("{", encoding="utf-8")
    assert undo() == 0
    assert (state(car), car.config_locale) == (before, factory)
    assert "переведёт Той" not in last_report(bundle)


@pytest.mark.parametrize("profile", PROFILES)
def test_cable_lost_on_the_last_cleanup(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Кабель выпал на уборке: «не гасить экран» снимает следующее нажатие той же кнопки."""
    car = make_car(profile)
    before = state(car)
    attach(monkeypatch, car)
    last = "settings delete global stay_on_while_plugged_in"
    car.lose_link_before = last
    press(tmp_path)
    assert ("global", None, "stay_on_while_plugged_in") in car.settings
    car.lose_link_before = None
    reconnect(car)
    assert press(tmp_path) == 0
    assert ("global", None, "stay_on_while_plugged_in") not in car.settings
    car.lose_link_before = last
    assert undo() != 0
    car.lose_link_before = None
    reconnect(car)
    assert undo() == 0
    assert state(car) == before
