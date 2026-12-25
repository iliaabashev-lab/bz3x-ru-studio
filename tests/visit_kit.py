"""Стенд кнопки 3: папка переноса с каталогом из трёх APK и подключённая поддельная машина.

Общий для сквозных тестов `run` (test_cli_run.py) и стресс-тестов (test_stress.py).
Фикстура `bundle` объявлена в conftest.py и вызывает make_bundle().
"""

from __future__ import annotations

import argparse
import contextlib
from collections.abc import Iterator
from dataclasses import replace
from pathlib import Path

import pytest

from bz3x_studio import cli, cli_visit
from bz3x_studio.apps.catalog import add_app
from bz3x_studio.bundle import ENV_BUNDLE
from bz3x_studio.car.device import DebugLog
from bz3x_studio.cli import ENV_TWIN_HOME, main
from bz3x_studio.orchestrator.actions import Device
from bz3x_studio.paths import ENV_DATA_ROOT
from bz3x_studio.registry import VehicleRegistry
from tests.apk_builder import assistant_apk, music_apk, navi_apk
from tests.car.test_phase0_profile import ANSWERS
from tests.conftest import NOW, VIN_A, fake_helper_dex
from tests.fake_car import FakeCar

HIDDEN = "com.example.music"
DRIVER = 10


def make_bundle(data_home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    """Папка переноса: список скрытия, каталог с ассистентом, навигатором и музыкой."""
    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    monkeypatch.delenv(ENV_TWIN_HOME, raising=False)
    root = tmp_path / "bundle"
    (root / "config").mkdir(parents=True)
    (root / "config" / "hide-packages.txt").write_text(f"{HIDDEN}\n", encoding="utf-8")
    repo = root / "offline_repo"
    for name, data, assistant in (
        ("assistant.apk", assistant_apk(), True),
        ("navi.apk", navi_apk(), False),
        ("music.apk", music_apk(), False),
    ):
        source = tmp_path / "incoming" / name
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_bytes(data)
        add_app(repo, source, assistant=assistant, now=NOW)
    monkeypatch.setenv(ENV_BUNDLE, str(root))
    monkeypatch.setattr(cli, "SLEEP", lambda _seconds: None)
    assert main(["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X"]) == 0
    return data_home


def attach(monkeypatch: pytest.MonkeyPatch, car: FakeCar) -> None:
    """Кнопка 3 работает с поддельной машиной вместо adb."""

    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        yield car, "CAR1"

    monkeypatch.setattr(cli, "_car_session", session)
    # Ожидания программы двигают время машины: отложенные записи Android ложатся на диск.
    monkeypatch.setattr(cli, "SLEEP", car.sleep)
    # helper.dex собирается в облаке и в дерево исходников не коммитится: тестам подменяем
    # поиск на готовую заглушку dex, чтобы путь установки через app_process64 работал.
    monkeypatch.setattr(cli, "helper_dex_or_none", fake_helper_dex)
    monkeypatch.setattr(cli_visit, "helper_dex_or_none", fake_helper_dex)


def answers(tmp_path: Path, **changes: object) -> str:
    path = tmp_path / "answers.json"
    path.write_text(replace(ANSWERS, **changes).to_json(), encoding="utf-8")  # type: ignore[arg-type]
    return str(path)


def report_paths(home: Path) -> list[Path]:
    """Отчёты визитов (папка визита) и остановок до визита (папка Фазы 0), по времени записи."""
    found = [
        *home.glob("vehicles/*/visits/*/*/visit-report.txt"),
        *home.glob("vehicles/*/phase0/*/visit-report.txt"),
    ]
    return sorted(found, key=lambda path: (path.stat().st_mtime_ns, path.parent.name))


def last_report(home: Path) -> str:
    found = report_paths(home)
    assert found, "отчёт визита не записан"
    return found[-1].read_text(encoding="utf-8")


def visit_statuses(home: Path) -> list[str]:
    with VehicleRegistry.open(home / "registry.sqlite3") as registry:
        key = registry.list_vehicles()[0].vehicle_key
        return [visit.status for visit in registry.history(key)]


def visits(home: Path) -> int:
    with VehicleRegistry.open(home / "registry.sqlite3") as registry:
        return len(registry.history(registry.list_vehicles()[0].vehicle_key))
