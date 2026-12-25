"""Падения приложений магнитолы после записи: разбор журнала crash и решение визита."""

from __future__ import annotations

from pathlib import Path

import pytest

from bz3x_studio import cli, cli_visit
from bz3x_studio.orchestrator.crashes import looping, new_crashes, parse_crashes
from tests.conftest import VIN_A
from tests.fake_car import FakeCar
from tests.obd.fake_els27 import FakeELS27, HeadUnit
from tests.test_cli_autopilot import autopilot, plug
from tests.test_two_wires import _usb_closed_by_reboot
from tests.test_undo import state
from tests.visit_kit import attach, last_report, visit_statuses

HVAC = "com.gxa.car.hvac"


def java(process: str, times: int = 1, reason: str = "") -> str:
    """Так падение Java пишет RuntimeInit, а logcat ставит перед каждой строкой время и тег."""
    head = "12-25 10:00:01.123  1234  1234 E AndroidRuntime: "
    text = reason or 'java.lang.NumberFormatException: For input string: "22,5"'
    lines = [
        "FATAL EXCEPTION: main",
        f"Process: {process}, PID: 1234",
        text,
        "\tat a.b.C.d(C.java)",
    ]
    return "".join(f"{head}{line}\n" for line in lines * times)


NATIVE = (
    "12-25 10:00:01.123  2222  2222 F DEBUG   : pid: 2100, tid: 2110, name: Binder:2100_1  "
    ">>> com.gxa.car.avm <<<\n"
)


def test_parse_java_native_and_system() -> None:
    system = (
        "12-25 10:00:01.123  900  950 E AndroidRuntime: *** FATAL EXCEPTION IN SYSTEM PROCESS: x\n"
        "12-25 10:00:01.123  900  950 E AndroidRuntime: java.lang.IllegalStateException: y\n"
    )
    found = parse_crashes("--------- beginning of crash\n" + java(HVAC, 2) + NATIVE + system)
    assert {name: crash.count for name, crash in found.items()} == {
        HVAC: 2,
        "com.gxa.car.avm": 1,
        "system_server": 1,
    }
    assert "22,5" in found[HVAC].reason
    assert found["system_server"].reason.startswith("java.lang.IllegalStateException")
    assert found[HVAC].text().startswith(f"{HVAC}: 2 раза, ")
    assert parse_crashes("") == {}


def test_crash_known_before_is_not_new() -> None:
    after = parse_crashes(java(HVAC, 3) + java("com.android.systemui", 2))
    assert [c.process for c in new_crashes({HVAC}, after)] == ["com.android.systemui"]
    assert [c.process for c in looping(after.values(), {"com.android.systemui"})] == [
        "com.android.systemui"
    ]


def visit(car: FakeCar, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> int:
    attach(monkeypatch, car)
    plug(monkeypatch, FakeELS27(HeadUnit(vin=VIN_A)))
    return autopilot(tmp_path)


def test_stock_app_crash_is_reported(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(vin=VIN_A)
    car.crash_log = java("com.old.crasher")
    car.crash_after_boot = java(HVAC) + java("com.old.crasher")
    assert visit(car, tmp_path, monkeypatch) == 1
    report = last_report(bundle)
    assert "Падали после записи, а раньше нет" in report
    assert HVAC in report
    assert "com.old.crasher" not in report
    assert "нажмите кнопку ОТКАТ" in report
    assert visit_statuses(bundle) == ["completed"]


def test_interface_crash_loop_undoes_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(vin=VIN_A)
    car.crash_after_boot = java("com.android.systemui", 2)
    before = state(car)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    _usb_closed_by_reboot(monkeypatch, car, fake)
    assert autopilot(tmp_path) == 2
    assert state(car) == before
    assert car.boots == 3, "проверка, возврат прежнего языка, закрытие режима USB"
    assert not fake.unit.usb_enabled
    report = last_report(bundle)
    assert "записанное в этом визите откачено" in report
    # Разъём USB владельца снова обычный и после отката.
    assert "служебный режим USB закрыт" in report
    assert visit_statuses(bundle) == ["rolled_back"]


@pytest.mark.parametrize("undo", [True, False])
def test_operator_walks_screens_and_decides(
    undo: bool, bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(vin=VIN_A)
    before = state(car)

    def walk(prompt: str) -> str:
        assert prompt == cli_visit.WALK_PROMPT
        car.crash_log += java(HVAC)
        return ""

    def confirm(question: str, *, assume_yes: bool) -> bool:
        return assume_yes or (undo and question == cli_visit.CRASH_UNDO_QUESTION)

    monkeypatch.setattr(cli_visit, "_attended", lambda _args: True)
    monkeypatch.setattr(cli, "_confirm", confirm)
    monkeypatch.setattr("builtins.input", walk)
    assert visit(car, tmp_path, monkeypatch) == (2 if undo else 1)
    assert HVAC in last_report(bundle)
    assert (state(car) == before) is undo


def test_unreadable_crash_log_is_a_warning(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(vin=VIN_A)
    car.fail["logcat"] = "logcat: Permission denied\n"
    assert visit(car, tmp_path, monkeypatch) == 0
    assert "Журнал падений Android не прочитан" in last_report(bundle)
