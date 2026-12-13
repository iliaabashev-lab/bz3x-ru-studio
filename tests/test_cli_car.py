"""Кнопка 2, паспорт, заводской архив и модуль 1 подряд на поддельной машине (Android 11 и 14)."""

from __future__ import annotations

import argparse
import contextlib
import subprocess
from collections.abc import Callable, Iterator
from pathlib import Path

import pytest

from bz3x_studio import cli
from bz3x_studio.bundle import ENV_BUNDLE
from bz3x_studio.car.device import DebugLog
from bz3x_studio.cli import ENV_TWIN_HOME, main
from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.orchestrator.actions import Device
from bz3x_studio.paths import ENV_DATA_ROOT
from tests.car.test_phase0_profile import ANSWERS
from tests.conftest import VIN_A
from tests.fake_car import FakeCar

MUSIC = "com.example.music"


@pytest.fixture
def home(data_home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    monkeypatch.delenv(ENV_TWIN_HOME, raising=False)
    bundle = tmp_path / "bundle"
    (bundle / "config").mkdir(parents=True)
    (bundle / "config" / "hide-packages.txt").write_text(
        f"# согласовано с владельцем\n{MUSIC}\ncom.gac.media\n", encoding="utf-8"
    )
    monkeypatch.setenv(ENV_BUNDLE, str(bundle))
    monkeypatch.setattr(cli, "SLEEP", lambda _seconds: None)
    return data_home


def attach(monkeypatch: pytest.MonkeyPatch, car: FakeCar, serial: str = "CAR1") -> None:
    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        yield car, serial

    @contextlib.contextmanager
    def device(_: argparse.Namespace) -> Iterator[Device]:
        yield car

    monkeypatch.setattr(cli, "_car_session", session)
    monkeypatch.setattr(cli, "_car_device", device)


def answers_file(tmp_path: Path) -> str:
    path = tmp_path / "answers.json"
    path.write_text(ANSWERS.to_json(), encoding="utf-8")
    return str(path)


def latest_profile(home: Path) -> Path:
    found = sorted(home.glob("vehicles/*/phase0/*/profile.json"))
    assert found, "паспорт не записан"
    return found[-1]


@pytest.mark.parametrize(
    ("make", "scenario"),
    [(FakeCar.android11, "сценарий B"), (lambda: FakeCar.android14(vin=VIN_A), "сценарий A")],
)
def test_button2_backup_and_module1_end_to_end(
    home: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    make: Callable[[], FakeCar],
    scenario: str,
) -> None:
    car = make()
    attach(monkeypatch, car)
    assert main(["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X"]) == 0
    capsys.readouterr()

    assert main(["car", "check", "--answers", answers_file(tmp_path)]) == 0
    out = capsys.readouterr().out
    assert "Паспорт машины собран" in out
    assert scenario in out
    assert "Можно: скрытие приложений" in out
    assert car.writes() == [], "кнопка 2 только читает"
    profile_path = latest_profile(home)
    profile = VehicleProfile.model_validate_json(profile_path.read_text(encoding="utf-8"))
    assert profile.users.driver_user_id == 10
    assert (profile_path.parent / "debug.jsonl").is_file()

    assert main(["car", "backup"]) == 0
    assert "Заводской архив снят" in capsys.readouterr().out
    assert car.writes() == []
    assert main(["car", "backup"]) == 0
    assert "уже был" in capsys.readouterr().out

    assert main(["loc", "apply", "--profile", str(profile_path), "--yes"]) == 0
    out = capsys.readouterr().out
    assert "все шаги проверены" in out
    assert car.locale(10) == "ru-RU,en-US"
    assert car.packages[MUSIC][10].hidden
    assert not car.packages[MUSIC][0].hidden


def test_button2_without_answers_reports_no_passport(
    home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    attach(monkeypatch, FakeCar.android11())
    assert main(["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X"]) == 0
    assert main(["car", "check", "--no-questions"]) == 0
    out = capsys.readouterr().out
    assert "Паспорт не собран: нет ответов оператора" in out
    assert main(["car", "backup"]) == 2
    assert "Паспорта этой машины нет" in capsys.readouterr().out


def test_button2_stops_on_other_car(
    home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    other = "LFV2A21K0A3000001"
    attach(monkeypatch, FakeCar.android14(vin=other))
    assert main(["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X"]) == 0
    assert main(["car", "check", "--answers", answers_file(tmp_path)]) == 2
    out = capsys.readouterr().out
    assert "не та машина" in out
    assert not list(home.glob("vehicles/*/phase0/*/profile.json"))


def test_runtime_verify_reports_missing_bundle(
    home: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    assert main(["runtime", "verify"]) == 2
    out = capsys.readouterr().out
    assert "нет Python папки переноса" in out
    assert "нет adb" in out


def test_car_commands_need_bundle_adb(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X"]) == 0
    assert main(["car", "check", "--no-questions"]) == 2
    assert "Нет adb в папке переноса" in capsys.readouterr().out


def test_pull_toy_copies_only_what_exists_and_skips_without_assistant(tmp_path: Path) -> None:
    from collections.abc import Sequence

    from bz3x_studio.car.device import AdbCar
    from bz3x_studio.cli import _pull_toy
    from bz3x_studio.twin.runner import AdbRunner, CommandResult

    calls: list[list[str]] = []

    def adb(argv: Sequence[str], timeout: float) -> CommandResult:
        calls.append(list(argv))
        if argv[-2:] == ["shell", "am get-current-user"]:
            return CommandResult(tuple(argv), 0, "10\n", "")
        if "pull" in argv and argv[-2].endswith("/toy.log"):
            (Path(argv[-1]) / "toy.log").write_text("ok\n", encoding="utf-8")
            return CommandResult(tuple(argv), 0, "1 file pulled\n", "")
        return CommandResult(tuple(argv), 1, "", "remote object does not exist")

    car = AdbCar(AdbRunner(Path("adb"), server_port=5039, serial="CAR", executor=adb))
    assert _pull_toy(car, tmp_path) == ("toy.log", []), "нет файла: не ошибка"
    assert (tmp_path / "toy" / "toy.log").is_file()
    assert any(
        argv[-2] == "/storage/emulated/10/Android/data/ru.bz3x.assistant/files/ui"
        for argv in calls
        if "pull" in argv
    )
    assert not any("push" in argv or "install" in " ".join(argv) for argv in calls)

    empty = tmp_path / "empty"
    empty.mkdir()
    nothing = AdbCar(
        AdbRunner(
            Path("adb"),
            server_port=5039,
            serial="CAR",
            executor=lambda argv, timeout: CommandResult(tuple(argv), 1, "", "нет"),
        )
    )
    got, problems = _pull_toy(nothing, empty)
    assert got is None
    assert problems == [
        "Файлы Тоя не забраны: пользователь не прочитан (am get-current-user: код 1: нет)."
    ]
    assert not (empty / "toy").exists()

    def slow(argv: Sequence[str], timeout: float) -> CommandResult:
        if argv[-2:] == ["shell", "am get-current-user"]:
            return CommandResult(tuple(argv), 0, "10\n", "")
        if "pull" in argv:
            raise subprocess.TimeoutExpired(list(argv), timeout)
        return CommandResult(tuple(argv), 1, "", "logcat: permission denied")

    stuck = tmp_path / "stuck"
    stuck.mkdir()
    got, problems = _pull_toy(
        AdbCar(AdbRunner(Path("adb"), server_port=5039, serial="CAR", executor=slow)), stuck
    )
    assert got is None
    assert problems[0] == "Той: toy.log не забран за 60 с (кабель или машина)."
    assert problems[-1].startswith("Журнал Тоя (logcat) не прочитан")
