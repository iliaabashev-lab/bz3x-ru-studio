"""Удержание экрана, чистка временной папки и сторожевой таймер на поддельной машине."""

from __future__ import annotations

from pathlib import Path

import pytest

from bz3x_studio.contracts.rollback_manifest import (
    FactoryOriginalRef,
    PackageSetHidden,
    SettingPut,
    SettingRestore,
    StepState,
)
from bz3x_studio.orchestrator.executor import Executor, RollbackRequired
from bz3x_studio.orchestrator.journal import WalJournal
from bz3x_studio.orchestrator.plan import PlannedStep, build_manifest
from bz3x_studio.orchestrator.session import PowerHold, read_lease, write_session
from bz3x_studio.orchestrator.watchdog import Watchdog, launcher_package
from tests.conftest import NOW, make_profile
from tests.fake_car import FakeCar

STAY_ON = ("global", None, "stay_on_while_plugged_in")
DRIVER = 11
MEDIA = "com.example.media"


def quiet(_: str) -> None:
    return None


@pytest.mark.parametrize("previous", [None, "0", "2"])
def test_power_hold_restores_previous_value(tmp_path: Path, previous: str | None) -> None:
    car = FakeCar()
    if previous is not None:
        car.settings[STAY_ON] = previous
    lease = tmp_path / "lease.json"
    hold = PowerHold(car, lease, quiet)
    assert hold.acquire() is None
    assert car.settings[STAY_ON] == "7"
    lease_data = read_lease(lease)
    assert lease_data is not None
    assert lease_data.previous == previous
    hold.release()
    if previous in (None, "0"):
        assert car.settings.get(STAY_ON, "0") == "0"
    else:
        assert car.settings[STAY_ON] == previous
    assert not lease.exists()


def test_power_hold_falls_back_to_settings_when_svc_is_closed(tmp_path: Path) -> None:
    car = FakeCar()
    car.fail["svc power"] = "java.lang.SecurityException: Permission Denial"
    hold = PowerHold(car, tmp_path / "lease.json", quiet)
    assert hold.acquire() is None
    assert car.settings[STAY_ON] == "7"


def test_power_hold_reports_when_car_refuses_everything(tmp_path: Path) -> None:
    car = FakeCar()
    car.fail["svc power"] = "java.lang.SecurityException: Permission Denial"
    car.fail["settings put global"] = "java.lang.SecurityException: Permission Denial"
    warning = PowerHold(car, tmp_path / "lease.json", quiet).acquire()
    assert warning is not None
    assert "не удержан" in warning


def test_lost_link_keeps_lease_and_next_session_restores_original(tmp_path: Path) -> None:
    car = FakeCar()
    car.settings[STAY_ON] = "2"
    lease = tmp_path / "lease.json"
    messages: list[str] = []
    with write_session(car, lease, messages.append) as report:
        car.link_lost = True
    assert lease.is_file()
    assert any("Удержание экрана не снято" in item for item in report.warnings)
    car.link_lost = False
    assert car.settings[STAY_ON] == "7"
    with write_session(car, lease, messages.append) as report:
        assert car.settings[STAY_ON] == "7"
    assert report.warnings == []
    assert car.settings[STAY_ON] == "2", "вернулось исходное значение, а не промежуточное 7"
    assert not lease.exists()


def test_session_cleans_tmp_at_start_and_end(tmp_path: Path) -> None:
    car = FakeCar()
    car.files["/data/local/tmp/bz3x/old.apk"] = b"x"
    with write_session(car, tmp_path / "lease.json", quiet):
        assert car.files == {}
        car.files["/data/local/tmp/bz3x/new.apk"] = b"y"
    assert car.files == {}


# --- сторож ---------------------------------------------------------------------------


def watchdog(car: FakeCar) -> Watchdog:
    dog = Watchdog(car, DRIVER, launcher="com.android.car.carlauncher", sleep=lambda _: None)
    dog.notify = quiet
    dog.baseline()
    return dog


@pytest.mark.parametrize(
    ("change", "words"),
    [
        ({"wakefulness": "Asleep"}, "засыпает"),
        ({"current_user": 10}, "профиль водителя"),
        ({"cpms_state": "SHUTDOWN_PREPARE"}, "сон"),
        ({"gear": 8}, "положении P"),
        ({"speed": 3.5}, "движется"),
    ],
)
def test_guard_pauses_when_car_is_not_safe(change: dict[str, object], words: str) -> None:
    car = FakeCar()
    dog = watchdog(car)
    assert dog.guard() is None
    for name, value in change.items():
        setattr(car, name, value)
    reason = dog.guard()
    assert reason is not None
    assert words in reason


def test_guard_pauses_on_lost_link() -> None:
    car = FakeCar()
    dog = watchdog(car)
    car.link_lost = True
    reason = dog.guard()
    assert reason is not None
    assert "Связь" in reason


def test_two_restarts_require_rollback() -> None:
    car = FakeCar()
    dog = watchdog(car)
    car.restart("com.android.systemui")
    assert dog.guard() is None, "один перезапуск только отмечается"
    car.restart("com.android.systemui")
    with pytest.raises(RollbackRequired, match=r"com\.android\.systemui"):
        dog.guard()


def test_process_down_then_up_counts_once() -> None:
    car = FakeCar()
    dog = watchdog(car)
    pid = car.processes.pop("com.android.car")
    dog.check_processes()
    car.processes["com.android.car"] = pid + 10
    dog.check_processes()
    assert dog.restarts == {"com.android.car": 1}


def test_launcher_package_from_resolve_activity() -> None:
    text = "priority=0 preferredOrder=0 match=0x108000\ncom.gac.launcher/.MainActivity\n"
    assert launcher_package(text) == "com.gac.launcher"
    assert launcher_package("No activity found\n") is None


def _manifest() -> tuple[PlannedStep, PlannedStep]:
    locale = PlannedStep(
        "center-locale",
        "test",
        SettingPut(namespace="system", key="system_locales", user_id=DRIVER, value="ru-RU"),
        SettingRestore(
            namespace="system", key="system_locales", user_id=DRIVER, previous_value="zh-CN"
        ),
        canary=True,
    )
    hide = PlannedStep(
        "center-hide-01",
        "test",
        PackageSetHidden(package=MEDIA, user_id=DRIVER, hidden=True),
        PackageSetHidden(package=MEDIA, user_id=DRIVER, hidden=False),
    )
    return locale, hide


FACTORY = FactoryOriginalRef.model_validate(
    {
        "backup_id": "0b7a2f1e-0000-4000-8000-000000000001",
        "content": "state_snapshot",
        "archive_relpath": "factory/state",
        "index_sha256": "a" * 64,
        "created_at": NOW.isoformat(),
    }
)


def test_canary_crash_rolls_back_everything(tmp_path: Path) -> None:
    car = FakeCar()
    car.settings[("system", DRIVER, "system_locales")] = "zh-CN"
    car.install(MEDIA, 0, DRIVER)
    manifest = build_manifest(make_profile(), _manifest(), FACTORY, created_at=NOW)
    dog = watchdog(car)
    original_sleep = dog.sleep

    def crash_during_settle(seconds: float) -> None:
        original_sleep(seconds)
        car.restart("com.android.systemui")

    dog.sleep = crash_during_settle
    journal = WalJournal(tmp_path / "wal.jsonl", manifest)
    result = Executor(
        manifest, journal, car, guard=dog.guard, canary_ok=dog.canary_ok, notify=quiet
    ).apply()
    assert result.outcome == "rolled_back"
    assert car.settings[("system", DRIVER, "system_locales")] == "zh-CN"
    assert not car.packages[MEDIA][DRIVER].hidden
    assert journal.state(1) is StepState.COMPENSATED
    assert journal.state(2) is StepState.PLANNED


def test_canary_lost_link_pauses_and_resumes(tmp_path: Path) -> None:
    car = FakeCar()
    car.settings[("system", DRIVER, "system_locales")] = "zh-CN"
    car.install(MEDIA, 0, DRIVER)
    manifest = build_manifest(make_profile(), _manifest(), FACTORY, created_at=NOW)
    dog = watchdog(car)
    dog.sleep = lambda _: setattr(car, "link_lost", True)
    wal = tmp_path / "wal.jsonl"
    result = Executor(
        manifest,
        WalJournal(wal, manifest),
        car,
        guard=dog.guard,
        canary_ok=dog.canary_ok,
        notify=quiet,
    ).apply()
    assert result.outcome == "paused"
    car.link_lost = False
    dog = watchdog(car)
    result = Executor(
        manifest,
        WalJournal(wal, manifest),
        car,
        guard=dog.guard,
        canary_ok=dog.canary_ok,
        notify=quiet,
    ).apply()
    assert result.outcome == "applied"
    assert car.packages[MEDIA][DRIVER].hidden
