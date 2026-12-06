"""Команды модуля 1 на поддельной машине: план, запись, статус, откат."""

from __future__ import annotations

import argparse
import contextlib
from collections.abc import Iterator
from pathlib import Path

import pytest

from bz3x_studio import cli
from bz3x_studio.cli import ENV_TWIN_HOME, main
from bz3x_studio.orchestrator.actions import DeviceShell
from bz3x_studio.paths import ENV_DATA_ROOT, DataLayout
from bz3x_studio.registry import VehicleRegistry
from tests.conftest import VIN_A, make_profile
from tests.fake_car import FakeCar

MEDIA = "com.example.media"
LOCALE = ("system", 11, "system_locales")


@pytest.fixture
def home(data_home: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    monkeypatch.delenv(ENV_TWIN_HOME, raising=False)
    return data_home


@pytest.fixture
def car(monkeypatch: pytest.MonkeyPatch) -> FakeCar:
    device = FakeCar()
    device.settings[LOCALE] = "zh-CN"
    device.install(MEDIA, 0, 11)

    @contextlib.contextmanager
    def fake_device(_: argparse.Namespace) -> Iterator[DeviceShell]:
        yield device

    monkeypatch.setattr(cli, "_car_device", fake_device)
    return device


def write_profile(path: Path, **changes: object) -> str:
    path.write_text(make_profile(**changes).model_dump_json(), encoding="utf-8")
    return str(path)


def prepare_registry(*, visit: bool = True, backup: bool = True) -> None:
    assert main(["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X"]) == 0
    if not visit:
        return
    with VehicleRegistry.open(DataLayout.discover().registry_db) as registry:
        opened = registry.start_visit(make_profile(), "Оператор")
        if backup:
            registry.register_backup(
                visit_id=opened.visit_id,
                kind="FACTORY_ORIGINAL",
                content="state_snapshot",
                archive_relpath="vehicles/factory/state.zip",
                index_sha256="c" * 64,
                size_bytes=1024,
            )


def test_plan_changes_nothing(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    profile = write_profile(tmp_path / "p.json")
    assert main(["loc", "plan", "--profile", profile]) == 0
    out = capsys.readouterr().out
    assert "system_locales = 'ru-RU,en-US'" in out
    assert f"скрыть приложение {MEDIA}" in out
    assert "вернуть настройку system/system_locales = 'zh-CN'" in out
    assert car.writes() == []


def test_apply_status_rollback(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    prepare_registry()
    profile = write_profile(tmp_path / "p.json")
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 0
    out = capsys.readouterr().out
    assert "все шаги проверены" in out
    assert car.settings[LOCALE] == "ru-RU,en-US"
    assert car.packages[MEDIA][11].hidden

    assert main(["loc", "status"]) == 0
    status = capsys.readouterr().out
    assert status.count("проверен") == 2
    run_id = status.split("Прогон ")[1].split()[0]

    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 0
    assert "Менять нечего" in capsys.readouterr().out

    assert main(["loc", "rollback", "--run", run_id, "--yes"]) == 0
    assert "Откат выполнен" in capsys.readouterr().out
    assert car.settings[LOCALE] == "zh-CN"
    assert not car.packages[MEDIA][11].hidden
    assert main(["loc", "rollback", "--run", run_id, "--yes"]) == 0
    assert "Откатывать нечего" in capsys.readouterr().out


def test_apply_refuses_without_prerequisites(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    profile = write_profile(tmp_path / "p.json")
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    assert "нет в реестре" in capsys.readouterr().out
    prepare_registry(visit=False)
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    assert "нет открытого визита" in capsys.readouterr().out
    with VehicleRegistry.open(DataLayout.discover().registry_db) as registry:
        registry.start_visit(make_profile(), "Оператор")
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    assert "FACTORY_ORIGINAL" in capsys.readouterr().out
    assert car.log == []


def test_apply_refuses_on_write_blockers(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    prepare_registry()
    profile = write_profile(tmp_path / "p.json", **{"slots.ota_state": "downloading"})
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    out = capsys.readouterr().out
    assert "СТОП: Состояние OTA: downloading" in out
    assert car.log == []


def test_other_car_or_build_is_refused(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    prepare_registry()
    profile = write_profile(tmp_path / "p.json")
    car.serial = "HU9999"
    car.current_user = 10
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    out = capsys.readouterr().out
    assert "другая машина" in out
    assert "войдите в профиль водителя" in out
    assert car.writes() == []


def test_failed_step_is_rolled_back_by_cli(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    prepare_registry()
    car.fail["pm hide"] = "Error: java.lang.SecurityException: shell cannot hide"
    profile = write_profile(tmp_path / "p.json")
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    out = capsys.readouterr().out
    assert "Шаг 2 не прошёл" in out
    assert "Откат выполнен" in out
    assert car.settings[LOCALE] == "zh-CN"


def test_paused_run_resumes(
    home: Path, car: FakeCar, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    prepare_registry()
    profile = write_profile(tmp_path / "p.json")
    # До `pm hide` 7 команд: 3 сверки машины, 2 чтения состояния, запись и проверка языка.
    car.lose_link_at = 7
    assert main(["loc", "apply", "--profile", profile, "--yes"]) == 2
    out = capsys.readouterr().out
    assert "Пауза" in out
    run_id = out.split("loc resume --run ")[1].split()[0]
    car.lose_link_at = None
    car.link_lost = False
    assert main(["loc", "resume", "--run", run_id, "--yes"]) == 0
    assert car.packages[MEDIA][11].hidden
    assert main(["loc", "resume", "--run", "нет-такого", "--yes"]) == 2
