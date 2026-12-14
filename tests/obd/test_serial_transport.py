"""COM-порт ELS27: запись не ждёт зависший адаптер дольше предела."""

from __future__ import annotations

import time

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


def transport(port: StuckPort) -> SerialTransport:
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
