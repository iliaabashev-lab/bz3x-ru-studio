"""Кнопка 3 (`run`) от начала до конца на поддельной машине Android 11 и 14.

Проверяется главный сценарий ТЗ: подключил кабель, нажал кнопку, всё прошло;
обрыв связи посреди записи и повторное нажатие; сухой прогон без единой записи;
перезагрузка и проверка, что всё сохранилось.
"""

from __future__ import annotations

import argparse
import contextlib
import json
from collections.abc import Iterator
from dataclasses import replace
from pathlib import Path

import pytest

from bz3x_studio import cli
from bz3x_studio.apps.catalog import add_app
from bz3x_studio.bundle import ENV_BUNDLE, find_bundle
from bz3x_studio.car.device import DebugLog
from bz3x_studio.cli import ENV_TWIN_HOME, main
from bz3x_studio.orchestrator.actions import Device
from bz3x_studio.paths import ENV_DATA_ROOT
from bz3x_studio.registry import VehicleRegistry
from tests.apk_builder import ASSISTANT, MIC, MUSIC, NAVI, assistant_apk, music_apk, navi_apk
from tests.car.test_phase0_profile import ANSWERS
from tests.conftest import NOW, VIN_A
from tests.fake_car import FakeCar

HIDDEN = "com.example.music"
DRIVER = 10


@pytest.fixture
def bundle(data_home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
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
    @contextlib.contextmanager
    def session(_: argparse.Namespace, log: DebugLog | None) -> Iterator[tuple[Device, str]]:
        yield car, "CAR1"

    monkeypatch.setattr(cli, "_car_session", session)


def answers(tmp_path: Path, **changes: object) -> str:
    path = tmp_path / "answers.json"
    path.write_text(replace(ANSWERS, **changes).to_json(), encoding="utf-8")  # type: ignore[arg-type]
    return str(path)


def last_report(home: Path) -> str:
    found = sorted(home.glob("vehicles/*/phase0/*/visit-report.txt"))
    assert found, "отчёт визита не записан"
    return found[-1].read_text(encoding="utf-8")


def visits(home: Path) -> int:
    with VehicleRegistry.open(home / "registry.sqlite3") as registry:
        return len(registry.history(registry.list_vehicles()[0].vehicle_key))


def test_dry_run_writes_nothing(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    car = FakeCar.android11()
    attach(monkeypatch, car)
    assert main(["run", "--dry-run", "--answers", answers(tmp_path)]) == 0
    out = capsys.readouterr().out
    assert car.writes() == [], "сухой прогон не пишет в машину ни байта"
    assert visits(bundle) == 0, "сухой прогон не открывает визит"
    assert "Сухой прогон: в машину ничего не записано." in out
    report = last_report(bundle)
    assert "Режим: сухой прогон" in report
    assert "Модуль 2, приборка: пропущен: приборку рисует QNX" in report
    assert report.count("установить ru.bz3x.assistant") == 1, "ассистент в плане один раз"
    assert VIN_A not in report


def test_one_button_android11_with_reboot_check(
    bundle: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    car = FakeCar.android11(recording=("com.gac.voiceassistant",))
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 0
    out = capsys.readouterr().out
    assert car.locale(DRIVER) == "ru-RU,en-US"
    assert car.packages[HIDDEN][DRIVER].hidden
    for package in (ASSISTANT, NAVI, MUSIC):
        assert car.packages[package][DRIVER].installed, package
        assert not car.packages[package][0].installed, f"{package} только водителю"
    assert car.packages[ASSISTANT][DRIVER].granted[MIC]
    assert car.boots == 1
    assert car.settings.get(("global", None, "stay_on_while_plugged_in")) is None, "экран вернули"
    assert not [path for path in car.files if path.startswith("/data/local/tmp/bz3x")]
    report = last_report(bundle)
    assert "Все записанные шаги на месте." in report
    assert "Перезагрузка: выполнена" in report
    assert "com.gac.voiceassistant" in report
    assert "Журнал команд adb" in report
    assert "Отчёт сохранён" in out

    car.log.clear()
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 0
    assert car.boots == 1, "повторное нажатие без записей не перезагружает магнитолу"
    assert car.writes() == [
        ("rm", "-rf", "/data/local/tmp/bz3x"),
        ("svc", "power", "stayon", "true"),
        ("rm", "-rf", "/data/local/tmp/bz3x"),
        ("settings", "delete", "global", "stay_on_while_plugged_in"),
    ], "повторное нажатие: в машине только удержание экрана и уборка временной папки"
    again = last_report(bundle)
    assert again.count("менять нечего") == 3
    assert f"{HIDDEN} из списка скрытия у водителя уже скрыт" in again
    assert "Перезагрузка: не нужна" in again
    assert "Проверка записанного раньше:\n  Все записанные шаги на месте." in again


def test_android14_cluster_bridge_and_voice(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android14(vin=VIN_A)
    attach(monkeypatch, car)
    code = main(["run", "--yes", "--answers", answers(tmp_path), "--only", "cluster,voice"])
    assert code == 0
    report = last_report(bundle)
    assert "сценарий A" in report
    assert "запустить ru.bz3x.assistant/.cluster.ClusterActivity на дисплее 2" in report
    assert "пропущен" in report, "закрытый дисплей приборки: запуск пропущен, не сбой"
    listeners = car.settings[("secure", DRIVER, "enabled_notification_listeners")]
    assert ASSISTANT in listeners
    assert car.locale(DRIVER) != "ru-RU,en-US", "--only: модуль 1 не запускался"


def test_unplugged_cable_then_second_press_finishes(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    attach(monkeypatch, car)
    car.lose_link_before = "pm install-create"
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 2
    report = last_report(bundle)
    assert "ОСТАНОВКА" in report
    assert "Нажмите кнопку ещё раз" in report
    assert car.locale(DRIVER) == "ru-RU,en-US", "модуль 1 записан до обрыва"
    assert not car.packages.get(ASSISTANT)

    car.lose_link_before = None
    car.link_lost = False
    assert main(["run", "--yes", "--answers", answers(tmp_path)]) == 0
    report = last_report(bundle)
    assert "Дописано после паузы" in report
    assert "Все записанные шаги на месте." in report
    assert car.packages[ASSISTANT][DRIVER].installed
    assert car.packages[NAVI][DRIVER].installed
    assert visits(bundle) == 1, "повторное нажатие продолжает тот же визит"


def test_blockers_stop_before_any_write(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    attach(monkeypatch, car)
    assert main(["run", "--yes", "--answers", answers(tmp_path, ready=False)]) == 2
    assert car.writes() == []
    report = last_report(bundle)
    assert "Запись запрещена: Оператор не подтвердил режим READY" in report


def test_persistence_failure_is_reported(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    attach(monkeypatch, car)
    original = car.reboot

    def reboot_loses_listener() -> object:
        result = original()
        car.settings[("system", DRIVER, "system_locales")] = "zh-CN"
        return result

    monkeypatch.setattr(car, "reboot", reboot_loses_listener)
    assert main(["run", "--yes", "--answers", answers(tmp_path), "--only", "center"]) == 1
    report = last_report(bundle)
    assert "НЕ СОХРАНИЛОСЬ" in report
    assert "system_locales" in report


def test_apps_command_lists_catalog(
    bundle: Path, capsys: pytest.CaptureFixture[str], tmp_path: Path
) -> None:
    assert main(["apps", "list"]) == 0
    out = capsys.readouterr().out
    assert f"{ASSISTANT} 1.0 (3), ассистент" in out
    assert "файлы целы" in out
    extra = tmp_path / "x.apk"
    extra.write_bytes(b"not an apk")
    assert main(["apps", "add", str(extra)]) == 2
    assert "не ZIP" in capsys.readouterr().out
    catalog = json.loads(
        (Path(find_bundle().offline_repo) / "apps" / "catalog.json").read_text(encoding="utf-8")
    )
    assert len(catalog["apps"]) == 3
