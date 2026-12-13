"""Подтверждения оператора, которые машина сама не сообщает (экраны 2 и 3 ТЗ).

Вопросы задаются в окне кнопки; для прогона без человека (тесты, повтор) ответы
берутся из JSON-файла. Ответ «нет» не останавливает чтение машины: он попадает
в паспорт и запрещает запись (VehicleProfile.write_blockers).
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path

from bz3x_studio.contracts.common import utc_now

MIN_VOLTAGE_V = 13.0


@dataclass(frozen=True, slots=True)
class OperatorAnswers:
    operator: str
    ready: bool
    voltage_12v: float | None
    seat_memory_ok: bool
    face_id_ok: bool
    keys_ok: bool
    ota_auto_update_off: bool
    no_pending_update: bool
    answered_at: datetime

    def to_json(self) -> str:
        data = asdict(self)
        data["answered_at"] = self.answered_at.isoformat()
        return json.dumps(data, ensure_ascii=False, indent=1) + "\n"


QUESTIONS: tuple[tuple[str, str], ...] = (
    ("ready", "Машина в режиме READY, селектор в P, стояночный тормоз затянут"),
    ("seat_memory_ok", "Память положений сидений у владельца работает (проверено до начала)"),
    ("face_id_ok", "Распознавание лица (Face ID) у владельца работает или не настроено"),
    ("keys_ok", "Ключи владельца (карта, телефон, брелок) работают"),
    ("ota_auto_update_off", "В меню машины выключено автообновление ПО по воздуху"),
    ("no_pending_update", "В меню обновлений нет скачанного или ожидающего установки обновления"),
)


def load_answers(path: Path) -> OperatorAnswers:
    data = json.loads(path.read_text(encoding="utf-8"))
    stamp = data.get("answered_at")
    return OperatorAnswers(
        operator=str(data.get("operator") or "оператор"),
        ready=bool(data["ready"]),
        voltage_12v=None if data.get("voltage_12v") is None else float(data["voltage_12v"]),
        seat_memory_ok=bool(data["seat_memory_ok"]),
        face_id_ok=bool(data["face_id_ok"]),
        keys_ok=bool(data["keys_ok"]),
        ota_auto_update_off=bool(data["ota_auto_update_off"]),
        no_pending_update=bool(data["no_pending_update"]),
        answered_at=datetime.fromisoformat(stamp) if stamp else utc_now(),
    )


def _yes(answer: str) -> bool | None:
    word = answer.strip().lower()
    if word in {"да", "д", "yes", "y"}:
        return True
    if word in {"нет", "н", "no", "n"}:
        return False
    return None


def ask_answers(
    ask: Callable[[str], str],
    say: Callable[[str], None],
    operator: str,
    *,
    ask_voltage: bool = True,
) -> OperatorAnswers:
    """Вопросы оператору по одному; неверный ответ спрашивается снова.

    ask_voltage=False: напряжение уже измерил ELS27 (ATRV), мультиметр не нужен.
    """
    say("Перед работой ответьте на вопросы о машине (да/нет).")
    values: dict[str, bool] = {}
    for key, question in QUESTIONS:
        while True:
            answer = _yes(ask(f"{question}? [да/нет]: "))
            if answer is not None:
                values[key] = answer
                break
            say("Ответьте «да» или «нет».")
    voltage: float | None = None
    while ask_voltage:
        text = ask(
            "Напряжение 12 В на клеммах АКБ по мультиметру, вольт (пусто, если мультиметра нет): "
        ).strip()
        if not text:
            break
        normalized = text.replace(",", ".")
        if re.fullmatch(r"\d{1,2}(\.\d{1,2})?", normalized) and 0 < float(normalized) <= 20:
            voltage = float(normalized)
            break
        say("Нужно число, например 13,6.")
    return OperatorAnswers(
        operator=operator,
        ready=values["ready"],
        voltage_12v=voltage,
        seat_memory_ok=values["seat_memory_ok"],
        face_id_ok=values["face_id_ok"],
        keys_ok=values["keys_ok"],
        ota_auto_update_off=values["ota_auto_update_off"],
        no_pending_update=values["no_pending_update"],
        answered_at=utc_now(),
    )
