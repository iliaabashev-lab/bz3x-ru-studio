"""Схема «ноутбук + 2 провода»: гость на экране ГУ и повторы через Enter у машины.

Входа в аккаунт и в профиль водителя с экрана нет: программа сама переключает ГУ с гостя
на постоянный профиль водителя (до Фазы 0, после перезагрузки, в loc resume и rollback).
Всё, что оператор устраняет у машины, не обрывает автопилот: совет и Enter для повтора.
"""

from __future__ import annotations

import argparse
import contextlib
import subprocess
from collections.abc import Callable, Iterator
from pathlib import Path

import pytest

from bz3x_studio import cli, cli_autopilot, cli_obd
from bz3x_studio.bundle import find_bundle
from bz3x_studio.car.connect import CarConnectError
from bz3x_studio.car.device import DebugLog
from bz3x_studio.cli import main
from bz3x_studio.orchestrator.actions import Device, DeviceLost
from bz3x_studio.paths import ENV_DATA_ROOT
from bz3x_studio.registry import VehicleRegistry
from bz3x_studio.twin.runner import CommandResult
from tests.conftest import VIN_A
from tests.fake_car import FakeCar, FakeUser
from tests.obd.fake_els27 import FakeELS27, HeadUnit
from tests.test_cli_autopilot import autopilot, plug
from tests.visit_kit import DRIVER, answers, attach, last_report, report_paths, visit_statuses

UNCHECKED = {"seat_memory_ok": None, "face_id_ok": None, "keys_ok": None}


def switches(car: FakeCar) -> list[tuple[str, ...]]:
    return [command for command in car.log if command[:2] == ("am", "switch-user")]


def operator(monkeypatch: pytest.MonkeyPatch, *fixes: Callable[[], None]) -> list[str]:
    """Оператор у машины: на каждый вопрос «Enter для повтора» выполняет следующее исправление."""
    asked: list[str] = []
    queue = list(fixes)

    def prompt(text: str) -> str:
        asked.append(text)
        assert queue, "лишний вопрос оператору"
        queue.pop(0)()
        return ""

    monkeypatch.setattr(cli_autopilot, "PROMPT", prompt)
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    return asked


def never_asked(monkeypatch: pytest.MonkeyPatch) -> None:
    def prompt(text: str) -> str:
        pytest.fail(f"вопрос оператору не ожидался: {text}")

    monkeypatch.setattr(cli_autopilot, "PROMPT", prompt)
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)


# --- гость на экране: кнопка 3 и автопилот от начала до закрытого визита -------------------


def test_run_from_guest_screen_to_closed_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(boot_guest=True)
    guest = car.add_guest()
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--answers", answers(tmp_path, **UNCHECKED)]) == 0
    assert switches(car) == [("am", "switch-user", str(DRIVER))] * 2, "до Фазы 0 и после загрузки"
    assert guest not in {user.user_id for user in car.users}, "гость удалён системой"
    assert car.current_user == DRIVER
    assert car.locale(DRIVER) == "ru-RU,en-US"
    assert car.boots == 1
    report = last_report(bundle)
    assert "переключила магнитолу на профиль водителя «Driver» (10)" in report
    assert "не смог проверить без входа в профиль владельца" in report
    assert "Перезагрузка: выполнена" in report
    assert "Все записанные шаги на месте." in report
    assert "Визит в реестре: закрыт: приёмка пройдена" in report
    assert visit_statuses(bundle) == ["completed"]
    with VehicleRegistry.open(bundle / "registry.sqlite3") as registry:
        key = registry.list_vehicles()[0].vehicle_key
        factory = registry.factory_original(key)
    assert factory is not None, "неизменяемый заводской снимок снят до записи"
    assert (bundle / factory.archive_relpath).is_dir()


def test_autopilot_from_guest_screen_to_closed_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A, boot_guest=True)
    car.add_guest()
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    never_asked(monkeypatch)
    assert (
        main(["autopilot", "--yes", "--answers", answers(tmp_path, voltage_12v=None, **UNCHECKED)])
        == 0
    )
    assert fake.procedure_state == [("3101AE65", 0, "FF")]
    assert switches(car) == [("am", "switch-user", str(DRIVER))] * 2
    assert car.locale(DRIVER) == "ru-RU,en-US"
    assert car.boots == 2, "проверочная перезагрузка и последняя, закрывающая режим USB"
    report = last_report(bundle)
    assert "Если на экране гость, войдите в профиль водителя" in report
    assert "VIN по CAN совпал с Android" in report
    assert "Кабель USB: 1 МБ туда и обратно, SHA-256 совпала." in report
    assert "Коды ГУ:" in report
    assert "Визит в реестре: закрыт: приёмка пройдена" in report
    assert visit_statuses(bundle) == ["completed"]


def test_no_driver_profile_stops_before_writing(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(
        users=[FakeUser(0, "System", "813"), FakeUser(11, "Guest", "114")], current_user=11
    )
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 2
    assert car.writes() == [], "до записи дело не дошло"
    report = last_report(bundle)
    assert "нет постоянного профиля водителя" in report
    saved = report_paths(bundle)[-1].parent / "driver-profile"
    assert "UserInfo{11:Guest:114}" in (saved / "pm_list_users.txt").read_text(encoding="utf-8")
    assert "Current user: 11" in (saved / "dumpsys_user.txt").read_text(encoding="utf-8")
    assert visit_statuses(bundle) == []


def test_driver_password_is_never_bypassed(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    car.users[1].credential = True
    car.add_guest()
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 2
    assert switches(car) == []
    assert car.writes() == []
    assert "пароль Android" in last_report(bundle)


def test_dry_run_on_guest_switches_nothing(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    car.add_guest()
    attach(monkeypatch, car)
    main(["run", "--dry-run", "--answers", answers(tmp_path)])
    assert car.writes() == []
    assert "При записи программа переключит магнитолу" in last_report(bundle)


def test_car_service_switch_when_am_is_ignored(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(am_switch_ignored=True)
    car.add_guest()
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--only", "center", "--answers", answers(tmp_path)]) == 0
    assert ("cmd", "car_service", "switch-user", str(DRIVER)) in car.log
    assert car.current_user == DRIVER


# --- loc resume и rollback с гостем на экране -------------------------------------------


def test_loc_resume_and_rollback_switch_from_guest(
    data_home: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    from tests.test_cli_loc import (
        LOCALE,
        MEDIA,
        prepare_registry,
        write_profile,
    )

    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    monkeypatch.delenv(cli.ENV_TWIN_HOME, raising=False)
    car = FakeCar()
    car.settings[LOCALE] = "zh-CN"
    car.install(MEDIA, 0, 11)

    @contextlib.contextmanager
    def fake_device(_: argparse.Namespace) -> Iterator[Device]:
        yield car

    monkeypatch.setattr(cli, "_car_device", fake_device)
    monkeypatch.setattr(cli, "SLEEP", car.sleep)
    prepare_registry()
    profile = write_profile(tmp_path / "p.json")
    car.lose_link_before = "pm hide"
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    run_id = capsys.readouterr().out.split("loc resume --run ")[1].split()[0]
    car.lose_link_before = None
    car.link_lost = False
    car.add_guest()
    assert main(["loc", "resume", "--run", run_id, "--yes"]) == 0
    assert car.current_user == 11
    assert car.packages[MEDIA][11].hidden
    car.add_guest()
    assert main(["loc", "rollback", "--run", run_id, "--yes"]) == 0
    assert car.current_user == 11
    assert car.settings[LOCALE] == "zh-CN"
    assert switches(car) == [("am", "switch-user", "11")] * 2


# --- повторы у машины через Enter ------------------------------------------------------


def test_adapter_missing_then_plugged(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    ports: list[str] = []
    monkeypatch.setattr(cli_obd, "PORTS", lambda: list(ports))
    monkeypatch.setattr(cli_autopilot, "ADAPTER_HINT", lambda: "Windows видит устройство.")
    asked = operator(monkeypatch, lambda: ports.append(fake.name))
    assert autopilot(tmp_path, "--only", "center") == 0
    assert len(asked) == 1
    assert visit_statuses(bundle) == ["completed"]


def test_no_ready_then_ready(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A), voltage=12.3)

    def ready() -> None:
        fake.voltage = 13.9

    plug(monkeypatch, fake)
    operator(monkeypatch, ready)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert "Включите READY" in capsys.readouterr().out
    assert fake.commands.count("3101AE65") == 1
    assert visit_statuses(bundle) == ["completed"]


def test_nrc22_waits_for_conditions_then_retries_once(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A, refuse={"3101AE65": 0x22}))
    plug(monkeypatch, fake)
    operator(monkeypatch, lambda: fake.unit.refuse.clear())
    assert autopilot(tmp_path, "--only", "center") == 0
    assert fake.commands.count("3101AE65") == 2, "одна попытка на каждое нажатие Enter"
    assert visit_statuses(bundle) == ["completed"]


@pytest.mark.parametrize("nrc", [0x33, 0x35, 0x36, 0x37])
def test_security_refusal_never_retries(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    nrc: int,
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A, refuse={"3101AE65": nrc}))
    plug(monkeypatch, fake)
    replies = iter(["", "", "q"])
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    monkeypatch.setattr(cli_autopilot, "PROMPT", lambda _text: next(replies))
    assert autopilot(tmp_path) == 2
    out = capsys.readouterr().out
    assert fake.commands.count("3101AE65") == 1, "Enter ищет ГУ по кабелю, процедуру не шлёт"
    assert "Параметры разработчика" in out
    assert fake.commands[fake.commands.index("3101AE65") + 1 :].count("1001") >= 1
    assert "0-ФЛЕШКА" not in out
    assert "флешк" not in out
    assert list(bundle.glob("vehicles/*/obd/*/obd_probe_report.json"))
    assert not car.log


def test_foreign_phone_then_unplugged(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    phone = [True]

    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        if phone[0]:
            raise CarConnectError(
                "Подключено несколько устройств: CAR1, PHONE9. Оставьте только машину."
            )
        yield car, "CAR1"

    monkeypatch.setattr(cli, "_car_session", session)
    monkeypatch.setattr(cli, "SLEEP", car.sleep)

    def unplug_phone() -> None:
        phone[0] = False

    operator(monkeypatch, unplug_phone)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert "Отключите от ноутбука телефон" in capsys.readouterr().out
    assert fake.commands.count("3101AE65") == 1, "процедура не повторялась ради adb"


def test_driver_missing_shows_inf_path(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)

    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        raise CarConnectError("Машина не подключилась за 120 с. Драйвер USB не установлен.")
        yield  # pragma: no cover

    monkeypatch.setattr(cli, "_car_session", session)
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: False)
    assert autopilot(tmp_path) == 2
    out = capsys.readouterr().out
    assert "android_winusb.inf" in out
    assert "usb_driver" in out


def test_bad_cable_then_replaced(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A, corrupt_pull=True)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake, adb_ready=True)

    def replace_cable() -> None:
        car.corrupt_pull = False

    operator(monkeypatch, replace_cable)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert visit_statuses(bundle) == ["completed"]


def test_gear_not_park_then_park(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A, gear=8)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake, adb_ready=True)

    def park() -> None:
        car.gear = 4

    asked = operator(monkeypatch, park)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert len(asked) == 1
    assert visit_statuses(bundle) == ["completed"]


def test_non_interactive_never_waits(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A), voltage=12.3)
    plug(monkeypatch, fake)
    never_asked(monkeypatch)
    assert autopilot(tmp_path, "--non-interactive") == 2
    assert "3101AE65" not in fake.commands


def test_operator_can_quit_with_q(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A), voltage=12.3)
    plug(monkeypatch, fake)
    monkeypatch.setattr(cli_autopilot, "PROMPT", lambda _text: "q")
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    assert autopilot(tmp_path) == 2


def test_usb_mode_closed_by_reboot_is_restored(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Перезагрузка закрыла служебный режим USB: автопилот включает его снова через ELS27."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    reboot, wait = car.reboot, car.wait_for_device

    def reboot_closes_usb() -> CommandResult:
        fake.unit.usb_enabled = False
        return reboot()

    def wait_needs_usb(timeout_s: float) -> CommandResult:
        if not fake.unit.usb_enabled:
            # Как настоящий adb: без устройства wait-for-device висит, процесс снимает таймаут.
            raise subprocess.TimeoutExpired(["adb", "wait-for-device"], timeout_s)
        return wait(timeout_s)

    monkeypatch.setattr(car, "reboot", reboot_closes_usb)
    monkeypatch.setattr(car, "wait_for_device", wait_needs_usb)
    never_asked(monkeypatch)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert fake.commands.count("3101AE65") == 2
    assert "После перезагрузки USB-отладка включена снова" in last_report(bundle)
    assert visit_statuses(bundle) == ["completed"]


def test_phone_on_laptop_is_not_taken_for_head_unit(monkeypatch: pytest.MonkeyPatch) -> None:
    """Регрессия аудита: видимый по adb телефон отменял включение USB-отладки ГУ."""
    from bz3x_studio.car.connect import AdbDevice

    class Link:
        def __init__(self, *_args: object, **_kwargs: object) -> None: ...
        def start(self) -> None: ...
        def stop(self) -> None: ...
        def devices(self) -> list[AdbDevice]:
            return [AdbDevice("PHONE9", "device")]

        def unit_serial(self, _name: str) -> str | None:
            return units["PHONE9"]

    units: dict[str, str | None] = {"PHONE9": "PHONE9"}
    answers_by_serial = {"PHONE9": {"pm": "feature:android.hardware.telephony\n", "getprop": "\n"}}

    class Runner:
        def __init__(self, _adb: Path, *, server_port: int, serial: str) -> None:
            self.serial = serial

        def shell(self, *args: str, timeout: float, check: bool) -> str:
            return answers_by_serial[self.serial][args[0]]

    monkeypatch.setattr(cli_autopilot, "CarLink", Link)
    monkeypatch.setattr(cli_autopilot, "AdbRunner", Runner)
    monkeypatch.setattr(cli, "_bundle_adb", lambda: Path("adb"))
    args = argparse.Namespace(adb_port=5039)
    assert not cli_autopilot._adb_visible(args, None, VIN_A), "телефон не ГУ"
    assert not cli_autopilot._adb_visible(args, "CAR1", VIN_A), "ждём серийник этой машины"
    units["PHONE9"] = "CAR1"
    assert cli_autopilot._adb_visible(args, "CAR1", VIN_A), "имя на кабеле другое, ГУ то же"
    answers_by_serial["PHONE9"]["getprop"] = VIN_A + "\n"
    assert cli_autopilot._adb_visible(args, None, VIN_A), "VIN Android совпал с CAN"
    answers_by_serial["PHONE9"] = {
        "pm": "feature:android.hardware.type.automotive\n",
        "getprop": "",
    }
    assert cli_autopilot._adb_visible(args, None, VIN_A)


def test_selinux_denial_in_autonomy_keeps_russian(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Android 11 отказал в одном свойстве по SELinux: язык на месте, визит закрыт."""
    car = FakeCar.android11(
        fail={"settings put global ntp_server": "java.lang.SecurityException: avc: denied"}
    )
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 0
    assert car.locale(DRIVER) == "ru-RU,en-US"
    report = last_report(bundle)
    assert "Слой автономности: записан, проверено шагов: 2, пропущено: 1" in report
    assert "1. язык ru-RU: в норме" in report
    assert visit_statuses(bundle) == ["completed"]


# --- регрессии третьего аудита ------------------------------------------------------------


def _usb_closed_by_reboot(monkeypatch: pytest.MonkeyPatch, car: FakeCar, fake: FakeELS27) -> None:
    reboot, wait = car.reboot, car.wait_for_device

    def reboot_closes_usb() -> CommandResult:
        fake.unit.usb_enabled = False
        return reboot()

    def wait_needs_usb(timeout_s: float) -> CommandResult:
        if not fake.unit.usb_enabled:
            # Как настоящий adb: без устройства wait-for-device висит, процесс снимает таймаут.
            raise subprocess.TimeoutExpired(["adb", "wait-for-device"], timeout_s)
        return wait(timeout_s)

    monkeypatch.setattr(car, "reboot", reboot_closes_usb)
    monkeypatch.setattr(car, "wait_for_device", wait_needs_usb)


def test_repeat_press_restores_usb_after_reboot(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """ГУ уже видно после прошлого нажатия: процедуры нет, но перезагрузка закрыла режим USB."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    fake.unit.usb_enabled = True
    plug(monkeypatch, fake)
    _usb_closed_by_reboot(monkeypatch, car, fake)
    never_asked(monkeypatch)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert fake.commands.count("3101AE65") == 1, "только после перезагрузки"
    assert "После перезагрузки USB-отладка включена снова" in last_report(bundle)
    assert visit_statuses(bundle) == ["completed"]


class _Unauthorized(dict[str, str]):
    def get(self, key: str, default: str | None = None) -> str:  # type: ignore[override]
        return "unauthorized"


def test_unauthorized_after_reboot_sends_no_procedure(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """ГУ видно, но ждёт «Разрешить»: служебная процедура по CAN не нужна."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    fake.unit.usb_enabled = True
    plug(monkeypatch, fake)
    monkeypatch.setattr(cli_autopilot, "ADB_STATES", lambda _args: _Unauthorized())
    _usb_closed_by_reboot(monkeypatch, car, fake)
    replies = iter(["", "q"])
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    monkeypatch.setattr(cli_autopilot, "PROMPT", lambda _text: next(replies))
    autopilot(tmp_path, "--only", "center")
    assert "3101AE65" not in fake.commands
    texts = [path.read_text(encoding="utf-8") for path in report_paths(bundle)]
    assert any("Разрешить" in text for text in texts)


def test_connect_retry_sends_usb_procedure_again(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    """Пока оператор ставил драйвер, ГУ закрыло режим USB: после Enter процедура снова."""
    car = FakeCar.android14(vin=VIN_A)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    driver = [False]

    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        if not driver[0] or not fake.unit.usb_enabled:
            raise CarConnectError("Машина не подключилась за 120 с. Драйвер USB не установлен.")
        yield car, "CAR1"

    monkeypatch.setattr(cli, "_car_session", session)
    monkeypatch.setattr(cli, "SLEEP", car.sleep)

    def install_driver() -> None:
        driver[0] = True
        fake.unit.usb_enabled = False  # режим USB закрылся по таймеру ГУ

    operator(monkeypatch, install_driver)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert fake.commands.count("3101AE65") == 2
    assert visit_statuses(bundle) == ["completed"]


def test_slow_head_unit_gets_enter_not_error(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    """Магнитола не ответила за 60 с: СТОП и Enter, второй проход доводит визит до конца."""
    car = FakeCar.android14(vin=VIN_A)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    slow = [True]

    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        if slow[0]:
            raise DeviceLost("am get-current-user: машина не ответила за 60 с")
        yield car, "CAR1"

    monkeypatch.setattr(cli, "_car_session", session)
    monkeypatch.setattr(cli, "SLEEP", car.sleep)

    def wait_a_minute() -> None:
        slow[0] = False

    operator(monkeypatch, wait_a_minute)
    assert autopilot(tmp_path, "--only", "center") == 0
    out = capsys.readouterr().out
    assert "СТОП: магнитола не ответила вовремя" in out
    assert "продолжит с того же места" in out
    assert "Ошибка:" not in out
    assert visit_statuses(bundle) == ["completed"]


def test_last_reboot_closes_usb_mode_and_saves_assistant_report(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """После визита служебный режим USB закрыт: телефон владельца снова работает в разъёме."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    _usb_closed_by_reboot(monkeypatch, car, fake)
    never_asked(monkeypatch)
    assert autopilot(tmp_path, "--only", "center") == 0
    assert car.boots == 2, "проверочная и последняя перезагрузки"
    assert fake.commands.count("3101AE65") == 2, "после последней режим USB не включается"
    assert not fake.unit.usb_enabled
    report = last_report(bundle)
    assert "служебный режим USB закрыт, разъём снова для телефона" in report
    assert "assistant-report.txt сохранён" in report
    saved = find_bundle().root / "assistant-report.txt"
    assert "== bZ3X assistant report, read-only" in saved.read_text(encoding="utf-8")
    assert visit_statuses(bundle) == ["completed"]


def test_failure_in_last_step_does_not_break_finished_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Сбой снимка ассистента или канала после визита: визит закрыт, в отчёте предупреждение."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)

    def broken(*_args: object) -> str:
        raise RuntimeError("команда sh запрещена для канала программы")

    monkeypatch.setattr(cli_autopilot.AutopilotHooks, "assistant_snapshot", broken)
    never_asked(monkeypatch)
    assert autopilot(tmp_path, "--only", "center") == 0
    report = last_report(bundle)
    assert "последний шаг (закрыть режим USB) не выполнен" in report
    assert visit_statuses(bundle) == ["completed"]


def test_stop_keeps_usb_mode_for_retry(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Остановка до записи: режим USB нужен для повтора, последней перезагрузки нет."""
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    code = main(
        [
            "autopilot",
            "--yes",
            "--non-interactive",
            "--answers",
            answers(tmp_path, voltage_12v=None, ready=False),
            "--only",
            "center",
        ]
    )
    assert code == 2
    assert car.boots == 0
    assert fake.unit.usb_enabled
    assert not (find_bundle().root / "assistant-report.txt").exists()


def test_wait_for_link_turns_adb_timeout_into_no() -> None:
    """Регрессия: настоящий adb wait-for-device по таймауту бросает исключение, а не код 1."""
    from bz3x_studio.orchestrator.visit import wait_for_link

    class Hanging:
        def reboot(self) -> CommandResult:
            return CommandResult(("reboot",), 0, "", "")

        def wait_for_device(self, timeout_s: float) -> CommandResult:
            raise subprocess.TimeoutExpired(["adb", "wait-for-device"], timeout_s)

    result = wait_for_link(Hanging(), 150)
    assert result.returncode == 1
    assert "150" in result.stderr


def test_loc_plan_on_guest_switches_nothing(
    data_home: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    """Регрессия аудита: loc plan только читает и не уводит магнитолу с гостя."""
    from tests.test_cli_loc import LOCALE, MEDIA, write_profile

    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    car = FakeCar()
    car.settings[LOCALE] = "zh-CN"
    car.install(MEDIA, 0, 11)
    guest = car.add_guest()

    @contextlib.contextmanager
    def fake_device(_: argparse.Namespace) -> Iterator[Device]:
        yield car

    monkeypatch.setattr(cli, "_car_device", fake_device)
    monkeypatch.setattr(cli, "SLEEP", car.sleep)
    profile = write_profile(tmp_path / "p.json")
    assert main(["loc", "plan", "--profile", profile]) == 0
    assert car.current_user == guest
    assert switches(car) == []
    assert car.writes() == []
    assert "переключит магнитолу" in capsys.readouterr().out


def test_adb_failure_while_switching_saves_diagnostics(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Регрессия аудита: сбой adb при выводе водителя — остановка с диагностикой, не трассировка."""
    from bz3x_studio import cli_visit
    from bz3x_studio.orchestrator.actions import ActionError

    car = FakeCar.android11()
    car.add_guest()
    attach(monkeypatch, car)

    def broken(*_args: object, **_kwargs: object) -> object:
        raise ActionError("pm list users: нет ответа")

    monkeypatch.setattr(cli_visit, "ensure_driver_profile", broken)
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 2
    report = last_report(bundle)
    assert "pm list users: нет ответа" in report
    assert "Сырой вывод о пользователях магнитолы" in report
    assert car.writes() == []
