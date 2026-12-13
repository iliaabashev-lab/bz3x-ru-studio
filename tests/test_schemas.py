from __future__ import annotations

import json
from pathlib import Path

from bz3x_studio.contracts.schema_export import SCHEMAS, export_schemas, stale_schemas

PROJECT_SCHEMAS = Path(__file__).resolve().parents[1] / "schemas"


def test_committed_schemas_match_models() -> None:
    stale = stale_schemas(PROJECT_SCHEMAS)
    assert stale == [], f"выполните `bz3x-studio schemas export`: устарели {stale}"


def test_export_is_deterministic(tmp_path: Path) -> None:
    first = [path.read_bytes() for path in export_schemas(tmp_path / "a")]
    second = [path.read_bytes() for path in export_schemas(tmp_path / "b")]
    assert first == second
    assert all(b"\r\n" not in data for data in first)


def test_requires_parking_is_required_in_schema() -> None:
    schema = json.loads((PROJECT_SCHEMAS / "voice_turn.schema.json").read_text(encoding="utf-8"))
    for name, definition in schema["$defs"].items():
        if "intent" in definition.get("properties", {}):
            assert "requires_parking" in definition["required"], name


def test_every_contract_exported() -> None:
    assert set(SCHEMAS) == {
        path.name.removesuffix(".schema.json") for path in PROJECT_SCHEMAS.glob("*.schema.json")
    }


def test_default_obd_profile_matches_schema() -> None:
    """Встроенный профиль ELS27 проходит модель, а схема в schemas/ совпадает с моделью."""
    from bz3x_studio.obd.profile import load_profile

    loaded = load_profile()
    schema = json.loads((PROJECT_SCHEMAS / "obd_profile.schema.json").read_text(encoding="utf-8"))
    assert schema["additionalProperties"] is False
    assert set(schema["required"]) >= {"head_unit", "buses", "operations", "procedures"}
    assert loaded.profile.head_unit.rx_id == "7AB"
