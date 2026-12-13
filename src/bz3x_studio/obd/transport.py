"""Канал к адаптеру ELM327/STN: протокол транспорта и обмен командами до приглашения «>».

Прямые вызовы pyserial живут только в serial_transport.py; здесь и выше код работает
с любым Transport, поэтому имитатор FakeELS27 подставляется без COM-порта.
"""

from __future__ import annotations

import re
import time
from collections.abc import Callable
from typing import Protocol

PROMPT = b">"
DEFAULT_TIMEOUT_S = 2.0
# Команды, которые пишут в энергонезависимую память адаптера: программа их не шлёт.
_NVM_WRITES = re.compile(r"^(ATPP|STSBR|STSATI|STSDI|STSAVE|STUIL|STUFC|STWBR)", re.IGNORECASE)


class ObdError(RuntimeError):
    """Сбой обмена с адаптером или машиной."""


class ObdTimeout(ObdError):
    """Адаптер не ответил приглашением «>» за отведённое время."""


class NvmWriteRefused(ObdError):
    """Команда записала бы настройки в память адаптера."""


class Transport(Protocol):
    """Последовательный порт: запись, чтение с таймаутом, смена скорости."""

    @property
    def name(self) -> str: ...

    def set_baudrate(self, baud: int) -> None: ...

    def write(self, data: bytes) -> None: ...

    def read(self, size: int, timeout_s: float) -> bytes: ...

    def reset_input(self) -> None: ...

    def close(self) -> None: ...


class ElmLink:
    """Команда адаптеру и ответ до «>». Эхо и пустые строки убираются."""

    def __init__(
        self,
        transport: Transport,
        *,
        monotonic: Callable[[], float] = time.monotonic,
        on_exchange: Callable[[str, str], None] | None = None,
    ) -> None:
        self.transport = transport
        self._monotonic = monotonic
        self._on_exchange = on_exchange

    def _read_until_prompt(self, timeout_s: float, shown: str) -> str:
        deadline = self._monotonic() + timeout_s
        buffer = bytearray()
        while PROMPT not in buffer:
            left = deadline - self._monotonic()
            if left <= 0:
                raise ObdTimeout(f"{shown}: адаптер не ответил за {timeout_s:.1f} с")
            buffer += self.transport.read(256, min(left, 0.2))
        text = buffer[: buffer.index(PROMPT)].decode("ascii", errors="replace")
        return text

    def command(self, command: str, timeout_s: float = DEFAULT_TIMEOUT_S) -> str:
        """Ответ адаптера без эха и приглашения; строки через \\n."""
        if _NVM_WRITES.match(command.replace(" ", "")):
            raise NvmWriteRefused(f"{command}: запись в память адаптера запрещена программой")
        self.transport.write(command.encode("ascii") + b"\r")
        raw = self._read_until_prompt(timeout_s, command)
        lines = [line.strip() for line in re.split(r"[\r\n]+", raw)]
        compact = command.replace(" ", "").upper()
        lines = [line for line in lines if line and line.replace(" ", "").upper() != compact]
        answer = "\n".join(lines)
        if self._on_exchange is not None:
            self._on_exchange(command, answer)
        return answer

    def start_raw(self, command: str) -> None:
        """Команда без ожидания «>»: мониторинг шины (ATMA, STM) печатает строки до остановки."""
        self.transport.write(command.encode("ascii") + b"\r")
        if self._on_exchange is not None:
            self._on_exchange(command, "(мониторинг)")

    def read_lines(self, timeout_s: float) -> list[str]:
        """Строки, пришедшие за timeout_s, без ожидания приглашения."""
        data = self.transport.read(4096, timeout_s)
        text = data.decode("ascii", errors="replace")
        return [line.strip() for line in re.split(r"[\r\n>]+", text) if line.strip()]

    def stop_raw(self, timeout_s: float = DEFAULT_TIMEOUT_S) -> str:
        """Любой символ останавливает мониторинг; адаптер печатает STOPPED и «>»."""
        self.transport.write(b"\r")
        try:
            return self._read_until_prompt(timeout_s, "остановка мониторинга")
        finally:
            self.transport.reset_input()
