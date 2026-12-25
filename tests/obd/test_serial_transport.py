"""COM-порт ELS27: запись не ждёт зависший адаптер дольше предела."""

from __future__ import annotations

import time
from typing import Any

import pytest
import serial

from bz3x_studio.obd import serial_transport
from bz3x_studio.obd.serial_transport import SerialTransport
from bz3x_studio.obd.transport import ObdError


class StuckPort:
    """Порт, из которого байты не уходят: адаптер завис."""

    def __init__(self, waiting: int | None) -> None:
        self.waiting = waiting
        self.written = b""

    def write(self, data: bytes) -> int:
        self.written += data
        return len(data)

    @property
    def out_waiting(self) -> int:
        if self.waiting is None:
            raise serial.SerialException("очередь не читается")
        return self.waiting

    def flush(self) -> None:  # pragma: no cover - вызов означал бы зависание
        raise AssertionError("flush ждёт без предела")


def transport(port: Any) -> SerialTransport:
    item = SerialTransport.__new__(SerialTransport)
    item._port = port
    item._device = "COM7"
    return item


def test_stuck_adapter_gives_error_instead_of_hanging(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(serial_transport, "WRITE_TIMEOUT_S", 0.2)
    port = StuckPort(waiting=5)
    start = time.monotonic()
    with pytest.raises(ObdError, match="не принимает данные"):
        transport(port).write(b"ATZ\r")
    assert time.monotonic() - start < 2
    assert port.written == b"ATZ\r"


def test_written_bytes_or_unknown_queue_return_at_once() -> None:
    transport(StuckPort(waiting=0)).write(b"ATI\r")
    transport(StuckPort(waiting=None)).write(b"ATI\r")


class PulledPort:
    """Кабель выдернут: pyserial бросает голый OSError, а не SerialException (Linux, macOS)."""

    timeout = 0.1
    baudrate = 115200

    def _gone(self, *_args: object) -> Any:
        raise OSError(5, "Input/output error")

    in_waiting = property(_gone)
    write = reset_input_buffer = close = _gone

    def read(self, _size: int) -> bytes:
        return b"E"


def test_pulled_cable_is_obd_error_everywhere() -> None:
    item = transport(PulledPort())
    for call in (lambda: item.write(b"ATI\r"), lambda: item.read(9, 0.1), item.reset_input):
        with pytest.raises(ObdError, match="COM7"):
            call()
    item.close()  # закрытие исчезнувшего порта не падает


@pytest.mark.parametrize(
    "error", [serial.SerialException("PermissionError(13)"), OSError(5), ValueError()]
)
def test_busy_or_broken_port_is_obd_error(
    monkeypatch: pytest.MonkeyPatch, error: Exception
) -> None:
    def refuse(*_args: object, **_kwargs: object) -> None:
        raise error

    monkeypatch.setattr(serial, "Serial", refuse)
    with pytest.raises(ObdError, match="порт COM9 не открылся"):
        SerialTransport("COM9")
