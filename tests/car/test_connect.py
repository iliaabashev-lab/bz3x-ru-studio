from __future__ import annotations

import subprocess
from collections.abc import Callable, Sequence
from pathlib import Path

import pytest

from bz3x_studio.car.connect import (
    HINTS,
    AdbDevice,
    CarConnectError,
    CarLink,
    parse_devices,
    validate_address,
)
from bz3x_studio.twin.runner import CommandResult

DEVICES_SAMPLE = """List of devices attached
emulator-5554          device product:sdk_car_x86_64 model:Car_on_x86_64 transport_id:1
ABC123                 unauthorized usb:1-1 transport_id:2
192.168.1.50:5555      offline transport_id:3
XYZ                    no permissions; see [http://developer.android.com/tools/device.html] usb:1-2

"""


def test_parse_devices_states() -> None:
    devices = parse_devices(DEVICES_SAMPLE)
    assert devices == [
        AdbDevice("emulator-5554", "device"),
        AdbDevice("ABC123", "unauthorized"),
        AdbDevice("192.168.1.50:5555", "offline"),
        AdbDevice("XYZ", "no permissions"),
    ]
    assert devices[0].is_emulator
    assert not devices[1].is_emulator
    assert parse_devices("* daemon started successfully\nList of devices attached\n\n") == []


@pytest.mark.parametrize(
    ("raw", "expected"),
    [
        ("192.168.1.50", "192.168.1.50:5555"),
        (" 10.0.0.7:5556 ", "10.0.0.7:5556"),
        ("car.local", "car.local:5555"),
    ],
)
def test_validate_address(raw: str, expected: str) -> None:
    assert validate_address(raw) == expected


@pytest.mark.parametrize("raw", ["", "a b", "192.168.1.50:", "host;rm -rf /"])
def test_validate_address_rejects(raw: str) -> None:
    with pytest.raises(CarConnectError):
        validate_address(raw)


def _probe(stdout: str, code: int = 0, stderr: str = "") -> CommandResult:
    return CommandResult(("shell",), code, stdout, stderr)


class FakeAdb:
    """adb-сервер машины: отвечает по сценарию, считает время по фальшивым часам."""

    def __init__(self, devices_outputs: list[str], *, start_output: str = "") -> None:
        self.devices_outputs = list(devices_outputs)
        self.start_output = start_output
        self.calls: list[list[str]] = []
        self.now = 0.0
        self.connect_output = "connected to 192.168.1.50:5555"
        # Ответы на контрольный отклик по порядку; последний повторяется.
        self.probe: list[CommandResult | type[Exception]] = [_probe("1\n")]
        self.fail_devices: list[Callable[[], Exception]] = []

    def execute(self, argv: Sequence[str], timeout: float) -> CommandResult:
        args = list(argv[3:])
        self.calls.append(args)
        if args[0] == "-s":
            answer = self.probe.pop(0) if len(self.probe) > 1 else self.probe[0]
            if isinstance(answer, type):
                raise subprocess.TimeoutExpired(list(argv), timeout)
            return answer
        if args[0] == "start-server":
            return CommandResult(tuple(argv), 0, "", self.start_output)
        if args[0] == "devices":
            if self.fail_devices:
                raise self.fail_devices.pop(0)()
            text = (
                self.devices_outputs.pop(0)
                if len(self.devices_outputs) > 1
                else self.devices_outputs[0]
            )
            return CommandResult(tuple(argv), 0, text, "")
        if args[0] == "connect":
            return CommandResult(tuple(argv), 0, self.connect_output, "")
        return CommandResult(tuple(argv), 0, "", "")

    def sleep(self, seconds: float) -> None:
        self.now += seconds

    def clock(self) -> float:
        return self.now


def _link(fake: FakeAdb, messages: list[str]) -> CarLink:
    return CarLink(
        Path("adb"),
        port=5039,
        executor=fake.execute,
        sleep=fake.sleep,
        clock=fake.clock,
        notify=messages.append,
    )


HEADER = "List of devices attached\n"


def test_wait_for_car_walks_through_states() -> None:
    fake = FakeAdb(
        [
            HEADER,
            HEADER,
            HEADER + "CAR1\tunauthorized\n",
            HEADER + "CAR1\tunauthorized\n",
            HEADER + "CAR1\tdevice\n",
        ]
    )
    messages: list[str] = []
    assert _link(fake, messages).wait_for_car(timeout_s=60, poll_s=3) == "CAR1"
    # Каждая подсказка печатается один раз, а не на каждом опросе.
    assert messages == [HINTS["none"], HINTS["unauthorized"]]
    assert all(call[:2] == ["devices", "-l"] for call in fake.calls[:-1])
    assert fake.calls[-1] == ["-s", "CAR1", "shell", "getprop sys.boot_completed"]


def test_device_is_ready_only_after_it_answers() -> None:
    """«device» без отклика (adbd перезапускается, Android грузится) дальше не передаётся."""
    fake = FakeAdb([HEADER + "CAR1\tdevice\n"])
    fake.probe = [
        _probe("", 1, "adb.exe: device offline"),
        subprocess.TimeoutExpired,
        _probe("\n"),
        _probe("1\n"),
    ]
    messages: list[str] = []
    assert _link(fake, messages).wait_for_car(timeout_s=60, poll_s=3) == "CAR1"
    assert messages == [HINTS["offline"], HINTS["booting"]]
    assert fake.now == 9


def test_silent_device_never_passes() -> None:
    fake = FakeAdb([HEADER + "CAR1\tdevice\n"])
    fake.probe = [_probe("", 1, "error: closed")]
    with pytest.raises(CarConnectError, match="не отвечает"):
        _link(fake, []).wait_for_car(timeout_s=9, poll_s=3)


def test_hung_adb_server_is_polled_again_then_named() -> None:
    def hung() -> Exception:
        return subprocess.TimeoutExpired(["adb", "devices"], 30)

    fake = FakeAdb([HEADER + "CAR1\tdevice\n"])
    fake.fail_devices = [hung]
    messages: list[str] = []
    assert _link(fake, messages).wait_for_car(timeout_s=60, poll_s=3) == "CAR1"
    assert messages == ["adb devices: нет ответа 30 с"]
    fake.fail_devices = [hung] * 10
    with pytest.raises(CarConnectError, match="adb devices: нет ответа"):
        _link(fake, []).wait_for_car(timeout_s=9, poll_s=3)


def test_blocked_or_hung_adb_gives_text_not_traceback() -> None:
    def blocked(_argv: Sequence[str], _timeout: float) -> CommandResult:
        raise PermissionError(5, "Отказано в доступе")

    def hung(argv: Sequence[str], timeout: float) -> CommandResult:
        raise subprocess.TimeoutExpired(list(argv), timeout)

    with pytest.raises(CarConnectError, match="adb не запускается"):
        CarLink(Path("adb"), executor=blocked).start()
    link = CarLink(Path("adb"), executor=hung)
    with pytest.raises(CarConnectError, match="нет ответа 60 с"):
        link.start()
    link.started_server = True
    link.stop()  # сбой остановки из finally не заслоняет главную причину
    assert not link.started_server


def test_emulator_is_not_a_car_unless_allowed() -> None:
    sample = HEADER + "emulator-5554\tdevice\n"
    with pytest.raises(CarConnectError, match="не видна"):
        _link(FakeAdb([sample]), []).wait_for_car(timeout_s=6, poll_s=3)
    assert (
        _link(FakeAdb([sample]), []).wait_for_car(allow_emulator=True, timeout_s=6)
        == "emulator-5554"
    )


def test_serial_selects_one_of_many() -> None:
    sample = HEADER + "CAR1\tdevice\nCAR2\tdevice\n"
    with pytest.raises(CarConnectError, match="несколько устройств"):
        _link(FakeAdb([sample]), []).wait_for_car(timeout_s=6)
    assert _link(FakeAdb([sample]), []).wait_for_car(serial="CAR2", timeout_s=6) == "CAR2"


def test_timeout_names_last_state() -> None:
    fake = FakeAdb([HEADER + "CAR1\toffline\n"])
    with pytest.raises(CarConnectError) as error:
        _link(fake, []).wait_for_car(timeout_s=9, poll_s=3)
    assert HINTS["offline"] in str(error.value)
    assert fake.now == pytest.approx(9)


def test_driver_diagnosis_while_car_not_visible() -> None:
    """Пока машина не видна, раз в 15 с спрашиваем, почему; одна подсказка печатается один раз."""
    fake = FakeAdb(
        [HEADER, HEADER, HEADER, HEADER, HEADER, HEADER, HEADER, HEADER + "CAR1\tdevice\n"]
    )
    asked: list[float] = []

    def diagnose() -> str | None:
        asked.append(fake.now)
        return "драйвер не установлен"

    messages: list[str] = []
    link = CarLink(
        Path("adb"),
        executor=fake.execute,
        sleep=fake.sleep,
        clock=fake.clock,
        notify=messages.append,
        diagnose=diagnose,
        diagnose_every_s=6,
    )
    assert link.wait_for_car(timeout_s=60, poll_s=3) == "CAR1"
    assert asked == [6, 12, 18]
    assert messages == [HINTS["none"], "драйвер не установлен"]


def test_timeout_explains_driver() -> None:
    link = CarLink(
        Path("adb"),
        executor=FakeAdb([HEADER]).execute,
        sleep=lambda _: None,
        clock=iter(range(0, 1000, 3)).__next__,
        notify=lambda _: None,
        diagnose=lambda: "драйвер не установлен",
        diagnose_every_s=3,
    )
    with pytest.raises(CarConnectError, match="драйвер не установлен"):
        link.wait_for_car(timeout_s=30, poll_s=3)


def test_no_permissions_fails_at_once() -> None:
    fake = FakeAdb([HEADER + "CAR1\tno permissions; see [http://x]\n"])
    with pytest.raises(CarConnectError, match="udev"):
        _link(fake, []).wait_for_car(timeout_s=60)
    assert fake.now == 0


def test_server_stopped_only_if_started_here() -> None:
    fake = FakeAdb([HEADER], start_output="* daemon started successfully")
    link = _link(fake, [])
    link.start()
    link.stop()
    assert ["kill-server"] in fake.calls

    shared = FakeAdb([HEADER], start_output="")
    link = _link(shared, [])
    link.start()
    link.stop()
    assert ["kill-server"] not in shared.calls


def test_connect_over_wifi() -> None:
    fake = FakeAdb([HEADER])
    link = _link(fake, [])
    assert link.connect("192.168.1.50") == "192.168.1.50:5555"
    assert ["connect", "192.168.1.50:5555"] in fake.calls
    fake.connect_output = "failed to connect to '192.168.1.50:5555': Connection refused"
    with pytest.raises(CarConnectError, match="одной сети"):
        link.connect("192.168.1.50")


class NamedAdb(FakeAdb):
    """Несколько устройств: имя на кабеле и свойства Android у каждого свои."""

    def __init__(self, devices: dict[str, dict[str, str]], extra: str = "") -> None:
        lines = "".join(f"{name}\tdevice\n" for name in devices)
        super().__init__([HEADER + lines + extra])
        self.props = devices

    def execute(self, argv: Sequence[str], timeout: float) -> CommandResult:
        args = list(argv[3:])
        if args[0] == "-s" and "sys.boot_completed" not in args[-1]:
            name = args[-1].split()[-1]
            return _probe(self.props[args[1]].get(name, "") + "\n")
        return super().execute(argv, timeout)


def test_unit_is_found_by_android_serial_when_cable_name_differs() -> None:
    # Прошивка 16.08_R: имя на кабеле из persist.product.serialno, в реестре ro.serialno.
    fake = NamedAdb({"PHONE1": {"ro.serialno": "PHONE1"}, "1234567": {"ro.serialno": "HU0001"}})
    messages: list[str] = []
    assert _link(fake, messages).wait_for_car(serial="HU0001", timeout_s=6) == "1234567"
    assert messages == []


def test_unit_without_ro_serialno_is_found_by_the_next_property() -> None:
    fake = NamedAdb({"1234567": {"persist.product.serialno": "AY5T-77"}})
    assert _link(fake, []).wait_for_car(serial="AY5T-77", timeout_s=6) == "1234567"


def test_foreign_device_is_never_taken_for_the_bound_unit() -> None:
    fake = NamedAdb({"PHONE1": {"ro.serialno": "PHONE1"}, "SILENT": {}})
    messages: list[str] = []
    with pytest.raises(CarConnectError, match="не видна"):
        _link(fake, messages).wait_for_car(serial="HU0001", timeout_s=9, poll_s=3)
    assert sum("Видно другое устройство (PHONE1, SILENT)" in text for text in messages) == 1


def test_bound_unit_waiting_for_permission_is_named() -> None:
    fake = NamedAdb({}, extra="1234567\tunauthorized\n")
    with pytest.raises(CarConnectError, match="не разрешило отладку"):
        _link(fake, []).wait_for_car(serial="HU0001", timeout_s=9, poll_s=3)
