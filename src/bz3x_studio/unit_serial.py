"""Серийный номер магнитолы: один порядок чтения для паспорта, реестра, отката и поиска по кабелю.

Прошивка 16.08_R называет магнитолу по USB значением persist.product.serialno, а не
ro.serialno, и сама допускает, что ro.serialno пуст. Поэтому свойства читаются по очереди.
Не прочитано ни одно: визит не останавливается, машину опознают VIN и сборка ПО.
"""

from __future__ import annotations

import re
from collections.abc import Callable

SERIAL_PROPS = (
    "ro.serialno",
    "ro.boot.serialno",
    "persist.sys.gac.serial.number",
    "persist.product.serialno",
)
# В паспорт вместо номера, которого магнитола не отдала. В реестр не пишется.
NOT_READ = "serial-not-read"
_VALID = re.compile(r"[A-Za-z0-9._\-]{1,64}")


def unit_serial(read: Callable[[str], str]) -> str | None:
    """Первое пригодное значение; read возвращает значение свойства Android или пустую строку."""
    for name in SERIAL_PROPS:
        value = read(name).strip()
        if _VALID.fullmatch(value):
            return value
    return None


def serial_from_props(props: dict[str, str]) -> str | None:
    return unit_serial(lambda name: props.get(name, ""))
