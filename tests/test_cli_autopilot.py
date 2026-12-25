"""Сквозные тесты autopilot, obd и run --obd-port: FakeELS27 в разъёме OBD, FakeCar по adb."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from bz3x_studio import cli_autopilot, cli_obd
from bz3x_studio.car.phase0 import STOCK_SETTINGS
from bz3x_studio.cli import main
from bz3x_studio.obd.power import LaptopPower
from tests.conftest import VIN_A, VIN_B
from tests.fake_car import FakeCar
from tests.obd.fake_els27 import FakeELS27, HeadUnit
from tests.visit_kit import answers, attach, last_report, report_paths, visit_statuses


def plug(
    monkeypatch: pytest.MonkeyPatch,
    fake: FakeELS27,
    *,
    adb_ready: bool = False,
    laptop: LaptopPower | None = None,
) -> None:
    """ELS27 в порту COM7; машина видна по adb, только когда ГУ включило USB-отладку."""
    monkeypatch.setattr(cli_obd, "TRANSPORT", lambda _port: fake)
    monkeypatch.setattr(cli_obd, "PORTS", lambda: [fake.name])
    monkeypatch.setattr(cli_obd, "LATENCY", lambda _port: 16)
    monkeypatch.setattr(cli_obd, "CLOCK", fake.clock)
    monkeypatch.setattr(cli_obd, "LAPTOP", lambda: laptop or LaptopPower(80, True))
    monkeypatch.setattr(
        cli_autopilot, "ADB_VISIBLE", lambda _args, _bound, _vin: adb_ready or fake.unit.usb_enabled
    )
    monkeypatch.setattr(cli_autopilot, "ADB_STATES", lambda _args: {})


def autopilot(tmp_path: Path, *extra: str) -> int:
    return main(["autopilot", "--yes", "--answers", answers(tmp_path, voltage_12v=None), *extra])


def test_autopilot_full_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path) == 0
    assert fake.unit.usb_enabled, "USB-отладка включена служебной процедурой"
    assert fake.procedure_state == [("3101AE65", 0, "FF")]
    assert not fake.violations
    report = last_report(bundle)
    assert "Диагностика ELS27" in report
    assert "VIN по CAN совпал с Android (VHAL)" in report
    assert "Кабель USB: 1 МБ туда и обратно, SHA-256 совпала." in report
    assert "Коды ГУ: осталась: U0146-87" in report
    assert "LatencyTimer драйвера FTDI 16 мс" in report
    assert "Визит в реестре: закрыт: приёмка пройдена" in report
    assert visit_statuses(bundle) == ["completed"]
    visit_dir = report_paths(bundle)[-1].parent
    probe = json.loads((visit_dir / "obd_probe_report.json").read_text(encoding="utf-8"))
    assert probe["procedure"]["outcome"] == "ok"
    assert VIN_A not in json.dumps(probe, ensure_ascii=False)
    profile = json.loads(
        next(bundle.glob("vehicles/*/phase0/*/profile.json")).read_text(encoding="utf-8")
    )
    assert profile["power"]["voltage_source"] == "elm327_atrv"
    assert "/data/local/tmp/bz3x/cable-test.bin" not in car.files, "уборка теста кабеля"


def test_obd_journal_stays_on_disk_even_without_adapter(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    attach(monkeypatch, FakeCar.android14(vin=VIN_A))
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    assert main(["obd", "check"]) == 0
    logs = sorted(bundle.rglob("obd-*.jsonl"))
    assert len(logs) == 1
    text = logs[0].read_text(encoding="utf-8")
    rows = [json.loads(line) for line in text.splitlines()]
    assert {"at", "kind", "port", "tx", "rx", "ms"} <= set(rows[0])
    assert VIN_A not in text
    assert VIN_A.encode().hex().upper() not in text
    assert fake.closed
    logs[0].rename(logs[0].with_suffix(".old"))  # файл закрыт: Windows даёт его переименовать
    monkeypatch.setattr(cli_obd, "PORTS", lambda: ["COM7"])
    fake.real_baud = 1
    assert main(["obd", "check"]) == 2
    rows = [json.loads(line) for line in next(bundle.rglob("obd-*.jsonl")).open(encoding="utf-8")]
    assert len([row for row in rows if row["tx"] == "ATI" and "error" in row]) == 5


def test_autopilot_refused_usb_wifi_path_only(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A, refuse={"3101AE65": 0x33}))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path) == 2
    out = capsys.readouterr().out
    assert "--adb-address" in out
    assert "флешк" not in out, "у машины только ноутбук и два провода"
    assert fake.commands.count("3101AE65") == 1, "отказ доступа: ни одного повтора"
    assert "1001" in fake.commands
    assert not car.log, "к машине по adb не обращались"
    reports = list(bundle.glob("vehicles/*/obd/*/obd_probe_report.json"))
    assert len(reports) == 1
    data = json.loads(reports[0].read_text(encoding="utf-8"))
    assert data["procedure"]["outcome"] == "refused"
    routine = [step for step in data["procedure"]["steps"] if step["request"] == "3101AE65"]
    assert routine == [{"request": "3101AE65", "response": "7F3133", "nrc": "33"}]


def test_autopilot_wifi_skips_usb_procedure(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path, "--adb-address", "192.168.1.50:5039", "--only", "center") == 0
    assert "3101AE65" not in fake.commands


def test_autopilot_stops_on_can_vin_conflict(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11(props={"persist.sys.vehicle.vin": VIN_B})
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake, adb_ready=True)
    assert autopilot(tmp_path) == 2
    report = last_report(bundle)
    assert "не совпал с VIN Android из persist.sys.vehicle.vin" in report
    cable = {"mkdir", "push", "rm"}
    assert {command[0] for command in car.writes()} <= cable, "до записи дело не дошло"
    assert visit_statuses(bundle) == []


def test_autopilot_bad_cable_stops(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A, corrupt_pull=True)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake, adb_ready=True)
    assert autopilot(tmp_path) == 2
    assert "другой суммой SHA-256" in last_report(bundle)
    assert visit_statuses(bundle) == []


def test_autopilot_low_laptop_battery(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    fake = FakeELS27()
    plug(monkeypatch, fake, laptop=LaptopPower(30, False))
    assert autopilot(tmp_path) == 2
    assert "Заряд ноутбука ниже 50 %" in capsys.readouterr().out
    assert not fake.commands, "адаптер не трогали"


def test_autopilot_dry_run_writes_nothing(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path, "--dry-run") == 0
    assert "3101AE65" not in fake.commands
    assert not car.log


def test_autopilot_clear_dtc_and_hard_reset(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A, new_dtcs_after_usb=[(bytes.fromhex("012300"), 0x01)]))
    plug(monkeypatch, fake)
    assert autopilot(tmp_path, "--clear-dtc", "--hard-reset", "--only", "center") == 0
    report = last_report(bundle)
    assert "Коды ГУ стёрты (14FFFFFF)" in report
    assert "Перезапуск ГУ по CAN: ГУ перезапущено" in report
    assert fake.unit.resets == 1
    assert fake.unit.dtcs == []


def test_autopilot_red_voltage_stops(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A), voltage=11.8)
    plug(monkeypatch, fake)
    assert autopilot(tmp_path) == 2
    assert "3101AE65" not in fake.commands
    assert list(bundle.glob("obd/*/obd_probe_report.json"))


def test_run_with_obd_port_uses_atrv(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    fake = FakeELS27(HeadUnit(vin=VIN_A), voltage=14.1)
    plug(monkeypatch, fake)
    code = main(
        [
            "run",
            "--dry-run",
            "--answers",
            answers(tmp_path),
            "--obd-port",
            "auto",
            "--only",
            "center",
        ]
    )
    assert code == 0
    profile = json.loads(
        next(bundle.glob("vehicles/*/phase0/*/profile.json")).read_text(encoding="utf-8")
    )
    assert profile["power"]["voltage_source"] == "elm327_atrv"
    assert profile["power"]["voltage_12v"] == 14.1
    assert "22F190" not in fake.commands, "для run нужен только замер ATRV"


def test_obd_check_service_and_import(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    plug(monkeypatch, fake)
    assert main(["obd", "check"]) == 0
    out = capsys.readouterr().out
    assert "Кодов неисправностей ГУ: 2" in out
    assert VIN_A not in out
    assert list(bundle.glob("obd/*/obd_probe_report.json"))
    assert main(["obd", "service", "--procedure", "ecu_hard_reset"]) == 0
    assert fake.unit.resets == 0, "по умолчанию сухой прогон"
    assert main(["obd", "service", "--procedure", "ecu_hard_reset", "--apply", "--yes"]) == 0
    assert fake.unit.resets == 1
    log = tmp_path / "журнал порта.txt"
    log.write_text(
        "ATSH72B\n22F190\n7AB101462F190"
        + VIN_A.encode().hex().upper()[:6]
        + "\n7AB21"
        + VIN_A.encode().hex().upper()[6:20]
        + "\n7AB22"
        + VIN_A.encode().hex().upper()[20:34]
        + "\n",
        encoding="utf-8",
    )
    assert main(["obd", "import-log", str(log)]) == 0
    assert (bundle / "obd_profile.json").is_file()
    assert main(["obd", "check"]) == 0
    assert "obd_profile.json" in capsys.readouterr().out


@pytest.mark.parametrize("readable", [True, False])
def test_chinese_firmware_is_written_without_flashing(
    readable: bool,
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    """Прошивка без русского: визит идёт до конца, экраны переводит Той.

    То же, если на самой bZ3X прочитать строки прошивки не удалось.
    """
    car = FakeCar.android14(vin=VIN_A)
    car.stock_russian = False if readable else None
    if not readable:
        car.add_package(STOCK_SETTINGS, 0, 10, system=True)
    attach(monkeypatch, car)
    plug(monkeypatch, FakeELS27(HeadUnit(vin=VIN_A)))
    assert autopilot(tmp_path) == 0
    # Второй язык китайский: английские надписи штатных экранов Той не переводит.
    assert car.locale(10) == "ru-RU,zh-CN"
    assert "переведёт Той" in capsys.readouterr().out
