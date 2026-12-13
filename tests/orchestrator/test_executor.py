from __future__ import annotations

import uuid
from datetime import timedelta
from pathlib import Path

import pytest

from bz3x_studio.contracts.rollback_manifest import (
    FactoryOriginalRef,
    OverlayFabricate,
    OverlayRemove,
    PackageSetHidden,
    RollbackManifest,
    SettingPut,
    SettingRestore,
    StepState,
    WalIntegrityError,
    WalStep,
)
from bz3x_studio.orchestrator.actions import (
    UnsupportedAction,
    parse_package_user_state,
)
from bz3x_studio.orchestrator.executor import (
    CanaryCheck,
    ExecutionError,
    Executor,
    Guard,
    RunResult,
)
from bz3x_studio.orchestrator.journal import WalJournal
from bz3x_studio.orchestrator.plan import PlannedStep, RunInfo, build_manifest, load_run, save_run
from tests.conftest import NOW, make_profile
from tests.fake_car import FakeCar

DRIVER = 11
MEDIA = "com.example.media"
LOCALE = ("system", DRIVER, "system_locales")
FACTORY = FactoryOriginalRef.model_validate(
    {
        "backup_id": "0b7a2f1e-0000-4000-8000-000000000001",
        "content": "state_snapshot",
        "archive_relpath": "factory/state.zip",
        "index_sha256": "a" * 64,
        "created_at": NOW.isoformat(),
    }
)


def locale_step(previous: str | None = None) -> PlannedStep:
    return PlannedStep(
        "center-locale",
        "test",
        SettingPut(namespace="system", key="system_locales", user_id=DRIVER, value="ru-RU,en-US"),
        SettingRestore(
            namespace="system", key="system_locales", user_id=DRIVER, previous_value=previous
        ),
    )


def hide_step(package: str = MEDIA, *, canary: bool = False) -> PlannedStep:
    return PlannedStep(
        f"hide-{package.rsplit('.', 1)[-1]}",
        "test",
        PackageSetHidden(package=package, user_id=DRIVER, hidden=True),
        PackageSetHidden(package=package, user_id=DRIVER, hidden=False),
        canary=canary,
    )


def manifest_of(*steps: PlannedStep) -> RollbackManifest:
    return build_manifest(make_profile(), steps, FACTORY, created_at=NOW)


def car() -> FakeCar:
    device = FakeCar()
    device.install(MEDIA, 0, DRIVER)
    return device


def run(
    manifest: RollbackManifest,
    wal: Path,
    device: FakeCar,
    *,
    guard: Guard | None = None,
    canary_ok: CanaryCheck | None = None,
) -> RunResult:
    executor = Executor(
        manifest,
        WalJournal(wal, manifest),
        device,
        guard=guard or (lambda: None),
        canary_ok=canary_ok or (lambda _: True),
        notify=lambda _: None,
    )
    return executor.apply()


def states(manifest: RollbackManifest, wal: Path) -> list[StepState]:
    journal = WalJournal(wal, manifest)
    return [journal.state(step.seq) for step in manifest.steps]


def test_apply_writes_wal_before_and_after_each_step(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(), hide_step())
    device = car()
    wal = tmp_path / "wal.jsonl"
    result = run(manifest, wal, device)
    assert result == RunResult("applied", (1, 2))
    assert device.settings[LOCALE] == "ru-RU,en-US"
    assert device.packages[MEDIA][DRIVER].hidden
    assert not device.packages[MEDIA][0].hidden, "у системного пользователя пакет не трогаем"
    journal = WalJournal(wal, manifest)
    assert [(r.step_seq, r.state) for r in journal.records] == [
        (seq, state)
        for seq in (1, 2)
        for state in (
            StepState.INTENT_LOGGED,
            StepState.APPLYING,
            StepState.APPLIED,
            StepState.VERIFIED,
        )
    ]
    again = run(manifest, wal, device)
    assert again == RunResult("applied", ())
    assert len(WalJournal(wal, manifest).records) == 8


def test_rollback_restores_previous_values_and_is_repeatable(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(previous=None), hide_step())
    device = car()
    wal = tmp_path / "wal.jsonl"
    run(manifest, wal, device)
    executor = Executor(manifest, WalJournal(wal, manifest), device, notify=lambda _: None)
    assert executor.rollback() == (2, 1)
    assert LOCALE not in device.settings, "ключа не было: откат его удаляет"
    assert not device.packages[MEDIA][DRIVER].hidden
    assert states(manifest, wal) == [StepState.COMPENSATED, StepState.COMPENSATED]
    assert (
        Executor(manifest, WalJournal(wal, manifest), device, notify=lambda _: None).rollback()
        == ()
    )


def test_rollback_puts_back_old_value(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(previous="zh-CN,en-US"))
    device = car()
    device.settings[LOCALE] = "zh-CN,en-US"
    wal = tmp_path / "wal.jsonl"
    run(manifest, wal, device)
    Executor(manifest, WalJournal(wal, manifest), device, notify=lambda _: None).rollback()
    assert device.settings[LOCALE] == "zh-CN,en-US"


def test_failed_command_rolls_back_started_steps(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(), hide_step())
    device = car()
    device.fail["pm hide"] = "Error: java.lang.SecurityException: Neither user 2000 nor current"
    wal = tmp_path / "wal.jsonl"
    result = run(manifest, wal, device)
    assert result.outcome == "rolled_back"
    assert result.failed_step == 2
    assert "SecurityException" in (result.reason or "")
    assert result.compensated == (2, 1)
    assert LOCALE not in device.settings
    journal = WalJournal(wal, manifest)
    failed = [r for r in journal.records if r.state is StepState.FAILED]
    assert [r.step_seq for r in failed] == [2]
    assert "SecurityException" in (failed[0].detail or "")
    with pytest.raises(ExecutionError, match="откат"):
        run(manifest, wal, device)


def test_silent_reset_by_car_is_caught_by_verification(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step())
    device = car()
    device.ignore.add("settings --user 11 put")
    result = run(manifest, tmp_path / "wal.jsonl", device)
    assert result.outcome == "rolled_back"
    assert "ожидалось 'ru-RU,en-US'" in (result.reason or "")


def test_lost_link_pauses_and_resumes_same_step(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(), hide_step())
    device = car()
    wal = tmp_path / "wal.jsonl"
    # 0-2: настройка и её проверка; связь пропадает на `pm hide`.
    device.lose_link_at = 2
    result = run(manifest, wal, device)
    assert result.outcome == "paused"
    assert "Связь с машиной пропала" in (result.reason or "")
    assert states(manifest, wal) == [StepState.VERIFIED, StepState.APPLYING]
    device.lose_link_at = None
    device.link_lost = False
    assert run(manifest, wal, device) == RunResult("applied", (2,))
    second = [r.state for r in WalJournal(wal, manifest).records if r.step_seq == 2]
    assert second == [
        StepState.INTENT_LOGGED,
        StepState.APPLYING,
        StepState.APPLIED,
        StepState.VERIFIED,
    ]


def test_torn_tail_is_cut_and_run_continues(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(), hide_step())
    device = car()
    wal = tmp_path / "wal.jsonl"
    device.lose_link_at = 2
    run(manifest, wal, device)
    with wal.open("a", encoding="utf-8") as handle:
        handle.write('{"manifest_id": "оборвано')
    device.lose_link_at = None
    device.link_lost = False
    assert run(manifest, wal, device).outcome == "applied"
    assert wal.read_text(encoding="utf-8").endswith("\n")
    assert "оборвано" not in wal.read_text(encoding="utf-8")


def test_foreign_or_broken_journal_is_refused(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step())
    other = manifest_of(locale_step())
    wal = tmp_path / "wal.jsonl"
    run(manifest, wal, car())
    with pytest.raises(WalIntegrityError, match="другого манифеста"):
        WalJournal(wal, other)
    lines = wal.read_text(encoding="utf-8").splitlines()
    wal.write_text("\n".join([lines[0], lines[2], lines[3]]) + "\n", encoding="utf-8")
    with pytest.raises(WalIntegrityError):
        WalJournal(wal, manifest)


def test_unsupported_action_is_refused_before_any_write(tmp_path: Path) -> None:
    step = PlannedStep(
        "overlay",
        "test",
        OverlayFabricate(
            overlay_name="com.android.shell:bz3x_ru",
            target_package="com.android.systemui",
            user_id=11,
            resources_sha256="a" * 64,
        ),
        OverlayRemove(overlay_name="com.android.shell:bz3x_ru", user_id=11),
    )
    manifest = manifest_of(step)
    device = car()
    wal = tmp_path / "wal.jsonl"
    with pytest.raises(UnsupportedAction, match="overlay_fabricate"):
        run(manifest, wal, device)
    assert not wal.exists()
    assert device.log == []


def test_guard_pauses_before_next_step(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(), hide_step())
    device = car()
    wal = tmp_path / "wal.jsonl"
    answers = iter([None, "Бортсеть 12,6 В"])
    result = run(manifest, wal, device, guard=lambda: next(answers))
    assert result == RunResult("paused", (1,), reason="Бортсеть 12,6 В")
    assert states(manifest, wal) == [StepState.VERIFIED, StepState.PLANNED]


def test_canary_rejected_by_operator_rolls_back(tmp_path: Path) -> None:
    manifest = manifest_of(hide_step(canary=True), locale_step())
    device = car()
    seen: list[int] = []

    def reject(steps: tuple[WalStep, ...]) -> bool:
        seen.append(len(steps))
        return False

    result = run(manifest, tmp_path / "wal.jsonl", device, canary_ok=reject)
    assert seen == [1]
    assert result.outcome == "rolled_back"
    assert result.compensated == (1,)
    assert not device.packages[MEDIA][DRIVER].hidden
    assert LOCALE not in device.settings


def test_rollback_survives_lost_link(tmp_path: Path) -> None:
    manifest = manifest_of(locale_step(), hide_step())
    device = car()
    wal = tmp_path / "wal.jsonl"
    run(manifest, wal, device)
    device.lose_link_at = len(device.log) + 2
    executor = Executor(manifest, WalJournal(wal, manifest), device, notify=lambda _: None)
    with pytest.raises(ExecutionError, match="повторите откат"):
        executor.rollback()
    device.lose_link_at = None
    device.link_lost = False
    assert Executor(manifest, WalJournal(wal, manifest), device, notify=lambda _: None).rollback()
    assert states(manifest, wal) == [StepState.COMPENSATED, StepState.COMPENSATED]
    assert not device.packages[MEDIA][DRIVER].hidden


def test_manifest_is_bound_to_profile_and_saved_run_round_trips(tmp_path: Path) -> None:
    with pytest.raises(ValueError, match="пуст"):
        manifest_of()
    hide_protected = PlannedStep(
        "hide-launcher",
        "test",
        PackageSetHidden(package="com.gac.launcher", user_id=DRIVER, hidden=True),
        PackageSetHidden(package="com.gac.launcher", user_id=DRIVER, hidden=False),
    )
    with pytest.raises(ValueError, match="производителю или Android"):
        manifest_of(hide_protected)
    manifest = build_manifest(
        make_profile(), [locale_step()], FACTORY, manifest_id=uuid.uuid4(), created_at=NOW
    )
    directory = tmp_path / str(manifest.manifest_id)
    save_run(directory, manifest, RunInfo("visit-1", "test", "1B"))
    loaded, info = load_run(directory)
    assert loaded == manifest
    assert info == RunInfo("visit-1", "test", "1B")
    assert loaded.created_at - NOW == timedelta(0)


def test_parse_package_user_state_takes_first_section() -> None:
    text = (
        "Packages:\n  Package [com.a.b] (1):\n"
        "    User 0: ceDataInode=1 installed=true hidden=false suspended=false\n"
        "    User 11: ceDataInode=2 installed=true hidden=true suspended=false\n"
        "Hidden system packages:\n  Package [com.a.b] (2):\n"
        "    User 11: ceDataInode=0 installed=false hidden=false suspended=false\n"
    )
    state = parse_package_user_state(text, 11)
    assert state is not None
    assert (state.installed, state.hidden) == (True, True)
    assert parse_package_user_state(text, 12) is None
    assert parse_package_user_state("Unable to find package: com.a.b", 0) is None
