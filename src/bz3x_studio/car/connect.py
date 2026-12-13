"""Поиск машины по adb: кабель USB или Wi-Fi, ожидание разрешения отладки на экране.

У машины свой сервер adb (порт 5039): двойник работает на 5038, а Android Studio
и программы для телефонов на 5037, и чужой сервер не перехватит машину.
"""

from __future__ import annotations

import re
import time
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from pathlib import Path

from bz3x_studio.twin.runner import Executor, subprocess_executor

CAR_ADB_PORT = 5039
_HOST_PORT = re.compile(r"^[A-Za-z0-9.\-]{1,253}(:\d{1,5})?$")

# Что сказать оператору, пока машина не готова. Ключ: состояние из `adb devices`.
HINTS: dict[str, str] = {
    "none": (
        "Машина не видна. Проверьте: кабель USB вставлен в разъём, через который идут "
        "данные (не только зарядка); на экране машины включена «Отладка по USB» в "
        "параметрах разработчика. Если машина подключена по Wi-Fi, запустите кнопку "
        "ещё раз и введите её адрес."
    ),
    "unauthorized": (
        "Машина видна, но не разрешила отладку. На экране машины появилось окно "
        "«Разрешить отладку?»: отметьте «Всегда разрешать с этого компьютера» и "
        "нажмите «Разрешить»."
    ),
    "offline": (
        "Машина видна, но не отвечает. Выньте и снова вставьте кабель или выключите "
        "и включите «Отладку по USB»."
    ),
    "no permissions": (
        "Linux не даёт доступа к USB-устройству. Добавьте правило udev для adb "
        "(пакет android-sdk-platform-tools-common) и переподключите кабель."
    ),
}


class CarConnectError(RuntimeError):
    """Машину не удалось найти или она не разрешила отладку."""


@dataclass(frozen=True, slots=True)
class AdbDevice:
    serial: str
    state: str

    @property
    def is_emulator(self) -> bool:
        return self.serial.startswith("emulator-")


def parse_devices(text: str) -> list[AdbDevice]:
    """Разбирает `adb devices -l`. Состояние «no permissions» состоит из двух слов."""
    devices: list[AdbDevice] = []
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith(("List of devices", "*")):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        state = "no permissions" if parts[1] == "no" else parts[1]
        devices.append(AdbDevice(parts[0], state))
    return devices


def validate_address(address: str) -> str:
    """Адрес машины в сети: хост или IP, порт по умолчанию 5555."""
    address = address.strip()
    if not _HOST_PORT.fullmatch(address):
        raise CarConnectError(f"адрес {address!r} не похож на IP или имя хоста")
    return address if ":" in address else f"{address}:5555"


class CarLink:
    """Свой сервер adb для машины: запуск, подключение по Wi-Fi, ожидание, остановка."""

    def __init__(
        self,
        adb: Path,
        *,
        port: int = CAR_ADB_PORT,
        executor: Executor = subprocess_executor,
        sleep: Callable[[float], None] = time.sleep,
        clock: Callable[[], float] = time.monotonic,
        notify: Callable[[str], None] = print,
        diagnose: Callable[[], str | None] | None = None,
        diagnose_every_s: float = 15,
    ) -> None:
        self._adb = adb
        # Пока машина не видна, раз в diagnose_every_s секунд: почему (драйвер USB на Windows).
        self._diagnose = diagnose
        self._diagnose_every_s = diagnose_every_s
        self.port = port
        self._execute = executor
        self._sleep = sleep
        self._clock = clock
        self._notify = notify
        self.started_server = False

    def _adb_cmd(self, args: Sequence[str], timeout: float = 30) -> tuple[int, str]:
        result = self._execute([str(self._adb), "-P", str(self.port), *args], timeout)
        return result.returncode, (result.stdout + result.stderr).strip()

    def start(self) -> None:
        code, output = self._adb_cmd(["start-server"], timeout=60)
        if code != 0:
            raise CarConnectError(f"adb не запустился: {output}")
        # adb пишет «daemon started successfully», только если сервер запущен этим вызовом.
        self.started_server = "started successfully" in output

    def stop(self) -> None:
        if self.started_server:
            self._adb_cmd(["kill-server"])
            self.started_server = False

    def connect(self, address: str) -> str:
        target = validate_address(address)
        code, output = self._adb_cmd(["connect", target], timeout=30)
        if code != 0 or not re.search(r"\b(already )?connected to\b", output):
            raise CarConnectError(
                f"Не удалось подключиться к {target}: {output or 'нет ответа'}. "
                "Ноутбук и машина должны быть в одной сети Wi-Fi, на машине включена "
                "отладка по сети."
            )
        return target

    def devices(self) -> list[AdbDevice]:
        code, output = self._adb_cmd(["devices", "-l"])
        if code != 0:
            raise CarConnectError(f"adb devices: {output}")
        return parse_devices(output)

    def wait_for_car(
        self,
        *,
        serial: str | None = None,
        allow_emulator: bool = False,
        timeout_s: float = 180,
        poll_s: float = 3,
    ) -> str:
        """Ждёт ровно одно устройство в состоянии device и возвращает его serial."""
        deadline = self._clock() + timeout_s
        last_state = ""
        told: list[str] = []
        diagnosis: str | None = None
        next_diagnose = self._clock() + self._diagnose_every_s
        while True:
            found = self.devices()
            if serial is not None:
                candidates = [device for device in found if device.serial == serial]
            else:
                candidates = [d for d in found if allow_emulator or not d.is_emulator]
            ready = [device for device in candidates if device.state == "device"]
            strangers = sorted(
                device.serial
                for device in found
                if serial is not None and device.serial != serial and device.state == "device"
            )
            if strangers and not ready and strangers != told:
                told = strangers
                self._notify(
                    f"Видно другое устройство ({', '.join(strangers)}), а ждём ГУ этой машины "
                    f"({serial}). Отключите телефон и проверьте, что кабель идёт в эту машину."
                )
            if len(ready) > 1:
                names = ", ".join(device.serial for device in ready)
                raise CarConnectError(
                    f"Подключено несколько устройств: {names}. Оставьте только машину."
                )
            if ready:
                return ready[0].serial
            state = candidates[0].state if candidates else "none"
            if state == "no permissions":
                raise CarConnectError(HINTS[state])
            if state != last_state:
                self._notify(HINTS.get(state, f"Состояние устройства: {state}. Ждём ..."))
                last_state = state
            if state == "none" and self._diagnose is not None and self._clock() >= next_diagnose:
                reason = self._diagnose()
                if reason and reason != diagnosis:
                    self._notify(reason)
                diagnosis = reason
                next_diagnose = self._clock() + self._diagnose_every_s
            if self._clock() >= deadline:
                why = diagnosis if state == "none" and diagnosis else None
                raise CarConnectError(
                    f"Машина не подключилась за {timeout_s:.0f} с. "
                    + (why or HINTS.get(state, f"Последнее состояние: {state}."))
                )
            self._sleep(poll_s)
