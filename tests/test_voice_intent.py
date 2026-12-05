from __future__ import annotations

import copy
from typing import Any

import pytest
from pydantic import ValidationError

from bz3x_studio.contracts.voice_intent import (
    AppOpen,
    ClimateTemperature,
    RouteTier,
    VoiceTurn,
    count_sentences,
)
from tests.conftest import NOW


def turn_data() -> dict[str, Any]:
    """«Поставь 22 градуса и включи подогрев руля»: два намерения, оффлайн."""
    return {
        "request_id": "a1b2c3d4-0000-4000-8000-000000000001",
        "created_at": NOW.isoformat(),
        "utterance": "поставь двадцать два градуса и включи подогрев руля",
        "route": "fast_path_offline",
        "route_reason": "климат и подогрев есть в оффлайн-грамматике",
        "intents": [
            {
                "intent_id": 1,
                "intent": "climate.temperature",
                "zone": "driver",
                "celsius": 22,
                "requires_parking": False,
            },
            {"intent_id": 2, "intent": "steering.heat", "on": True, "requires_parking": False},
        ],
        "spoken_reply": "Ставлю 22 градуса и включаю подогрев руля.",
    }


def search_turn() -> dict[str, Any]:
    data = turn_data()
    data.update(
        {
            "utterance": "найди ближайшую зарядку",
            "route": "geo_web_search",
            "route_reason": "поиск места рядом",
            "intents": [
                {
                    "intent_id": 1,
                    "intent": "web.search",
                    "query": "электрозарядка",
                    "use_location": True,
                    "requires_parking": False,
                }
            ],
            "spoken_reply": "Ближайшая зарядка на ул. Ленина, д. 5. Построить маршрут?",
            "card": {
                "title": "Зарядка 60 кВт",
                "address": "ул. Ленина, 5",
                "point": {"lat": 58.14, "lon": 52.66},
                "distance_m": 1200,
                "actions": [
                    {"kind": "navigate", "label": "Маршрут", "point": {"lat": 58.14, "lon": 52.66}},
                    {"kind": "dismiss", "label": "Закрыть"},
                ],
            },
        }
    )
    return data


def _invalid(data: dict[str, Any], match: str) -> None:
    with pytest.raises(ValidationError, match=match):
        VoiceTurn.model_validate(data)


def test_multi_intent_offline_turn() -> None:
    turn = VoiceTurn.model_validate(turn_data())
    assert turn.route is RouteTier.FAST_PATH_OFFLINE
    assert isinstance(turn.intents[0], ClimateTemperature)
    assert [intent.intent for intent in turn.intents] == ["climate.temperature", "steering.heat"]


def test_search_turn_with_card() -> None:
    turn = VoiceTurn.model_validate(search_turn())
    assert turn.card is not None
    assert turn.card.actions[0].point is not None


def test_requires_parking_has_no_default() -> None:
    data = turn_data()
    del data["intents"][1]["requires_parking"]
    _invalid(data, "requires_parking")


def test_video_cannot_run_while_moving() -> None:
    data = turn_data()
    data["route"] = "smart_nlu"
    data["intents"] = [
        {"intent_id": 1, "intent": "app.open", "app": "video", "requires_parking": False}
    ]
    _invalid(data, "нужен флаг стоянки")
    data["intents"][0]["requires_parking"] = True
    turn = VoiceTurn.model_validate(data)
    allowed, blocked = turn.split_by_motion(30)
    assert allowed == ()
    assert isinstance(blocked[0], AppOpen)
    assert turn.split_by_motion(0) == (turn.intents, ())


def test_unknown_intent_rejected() -> None:
    data = turn_data()
    data["intents"][0] = {"intent_id": 1, "intent": "door.unlock", "requires_parking": True}
    _invalid(data, "door.unlock")


def test_offline_path_cannot_search() -> None:
    data = search_turn()
    data["route"] = "fast_path_offline"
    data["card"] = None
    _invalid(data, "оффлайн-контур не выполняет")


def test_offline_route_only_home_or_work() -> None:
    data = turn_data()
    data["intents"] = [
        {
            "intent_id": 1,
            "intent": "nav.route",
            "destination": "place",
            "place": {"lat": 55.75, "lon": 37.62},
            "requires_parking": False,
        }
    ]
    _invalid(data, "только домой и на работу")
    data["intents"][0] = {
        "intent_id": 1,
        "intent": "nav.route",
        "destination": "home",
        "requires_parking": False,
    }
    VoiceTurn.model_validate(data)


def test_offline_path_has_no_card() -> None:
    data = turn_data()
    data["card"] = copy.deepcopy(search_turn()["card"])
    _invalid(data, "карточка")


def test_search_tier_needs_search_intent() -> None:
    data = turn_data()
    data["route"] = "geo_web_search"
    _invalid(data, "без намерения web.search")


def test_reply_limited_to_two_sentences() -> None:
    data = turn_data()
    data["spoken_reply"] = "Ставлю 22 градуса. Включаю подогрев руля. Что-нибудь ещё?"
    _invalid(data, "двух фраз")


@pytest.mark.parametrize(
    ("text", "count"),
    [
        ("Ближайшая зарядка на ул. Ленина, д. 5. Построить маршрут?", 2),
        ("Готово", 1),
        ("До цели 12 км. Время в пути 15 мин. Пробок нет!", 3),
        ("Осталось 5 км. до поворота, потом 2 мин. по прямой.", 1),
        ("Купите хлеб, молоко и т.д. Напомнить?", 2),
        ("Ок… Едем.", 2),
    ],
)
def test_count_sentences(text: str, count: int) -> None:
    assert count_sentences(text) == count


def test_intent_ids_follow_order() -> None:
    data = turn_data()
    data["intents"][1]["intent_id"] = 3
    _invalid(data, "подряд")


def test_at_most_five_intents() -> None:
    data = turn_data()
    data["intents"] = [
        {"intent_id": i, "intent": "climate.ac", "on": True, "requires_parking": False}
        for i in range(1, 7)
    ]
    _invalid(data, "intent_id|at most 5")


def test_temperature_step_and_range() -> None:
    data = turn_data()
    data["intents"][0]["celsius"] = 22.3
    _invalid(data, "multiple of 0.5")
    data["intents"][0]["celsius"] = 40
    _invalid(data, "less than or equal to 32")


def test_absolute_volume_is_not_negative() -> None:
    data = turn_data()
    data["intents"] = [
        {
            "intent_id": 1,
            "intent": "media.volume",
            "mode": "set",
            "value": -5,
            "requires_parking": False,
        }
    ]
    _invalid(data, "от 0 до 100")
    data["intents"][0]["mode"] = "delta"
    VoiceTurn.model_validate(data)


def test_navigate_button_needs_point() -> None:
    data = search_turn()
    del data["card"]["actions"][0]["point"]
    _invalid(data, "точка нужна")
