from __future__ import annotations

import copy
import json
from datetime import timedelta
from typing import Any
from uuid import UUID

import pytest
from pydantic import ValidationError

from bz3x_studio.contracts.rollback_manifest import (
    RollbackManifest,
    StepState,
    WalIntegrityError,
    WalRecord,
    WalRecordBody,
    load_wal_jsonl,
)
from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from tests.conftest import FINGERPRINT, NOW, make_profile

MANIFEST_ID = UUID("0b6d7d1e-4a59-4d2e-9a4e-2f8a3c1d9e11")
APK = "b" * 64


def _step(
    seq: int, step_id: str, action: dict[str, Any], compensation: dict[str, Any]
) -> dict[str, Any]:
    return {
        "seq": seq,
        "step_id": step_id,
        "module": "localization",
        "action": action,
        "compensation": compensation,
    }


def manifest_data(profile: VehicleProfile) -> dict[str, Any]:
    canary = _step(
        1,
        "canary-setting",
        {
            "kind": "setting_put",
            "namespace": "secure",
            "key": "bz3x_canary",
            "user_id": 11,
            "value": "1",
        },
        {
            "kind": "setting_restore",
            "namespace": "secure",
            "key": "bz3x_canary",
            "user_id": 11,
            "previous_value": None,
        },
    )
    canary["canary"] = True
    return {
        "manifest_id": str(MANIFEST_ID),
        "vehicle_key": profile.vehicle_key,
        "build_fingerprint": FINGERPRINT,
        "profile_sha256": profile.digest(),
        "driver_user_id": 11,
        "factory_original": {
            "backup_id": "3c4d5e6f-0000-4000-8000-000000000001",
            "content": "state_snapshot",
            "archive_relpath": "vehicles/v-0123456789abcdef0123/factory/index.json",
            "index_sha256": "c" * 64,
            "created_at": NOW.isoformat(),
        },
        "created_at": NOW.isoformat(),
        "steps": [
            canary,
            _step(
                2,
                "install-keyboard",
                {
                    "kind": "install_package",
                    "package": "ru.example.keyboard",
                    "user_id": 11,
                    "version_code": 42,
                    "apk_sha256": [APK],
                },
                {"kind": "uninstall_package", "package": "ru.example.keyboard", "user_id": 11},
            ),
            _step(
                3,
                "hide-media",
                {
                    "kind": "package_set_hidden",
                    "package": "com.example.media",
                    "user_id": 11,
                    "hidden": True,
                },
                {
                    "kind": "package_set_hidden",
                    "package": "com.example.media",
                    "user_id": 11,
                    "hidden": False,
                },
            ),
            _step(
                4,
                "locale-ru",
                {"kind": "locale_set", "locales": ["ru-RU", "en-US"]},
                {"kind": "locale_set", "locales": ["zh-CN"]},
            ),
        ],
    }


@pytest.fixture
def manifest(profile: VehicleProfile) -> RollbackManifest:
    return RollbackManifest.model_validate(manifest_data(profile))


class Journal:
    """Пишет журнал так же, как исполнитель: каждая запись ссылается на хэш предыдущей."""

    def __init__(self) -> None:
        self.records: list[WalRecord] = []

    def append(self, step_seq: int, state: StepState) -> WalRecord:
        previous = self.records[-1].record_sha256 if self.records else None
        body = WalRecordBody(
            manifest_id=MANIFEST_ID,
            record_seq=len(self.records) + 1,
            step_seq=step_seq,
            state=state,
            at=NOW + timedelta(seconds=len(self.records)),
            prev_record_sha256=previous,
        )
        record = WalRecord.seal(body)
        self.records.append(record)
        return record

    def text(self) -> str:
        return "".join(record.to_jsonl() for record in self.records)


def _apply(journal: Journal, step_seq: int, *states: StepState) -> None:
    for state in states:
        journal.append(step_seq, state)


FULL_APPLY = (StepState.INTENT_LOGGED, StepState.APPLYING, StepState.APPLIED, StepState.VERIFIED)


def test_manifest_is_valid(manifest: RollbackManifest, profile: VehicleProfile) -> None:
    manifest.check_against_profile(profile)
    assert manifest.step(2).action.kind == "install_package"


def _invalid(data: dict[str, Any], match: str) -> None:
    with pytest.raises(ValidationError, match=match):
        RollbackManifest.model_validate(data)


def test_compensation_must_be_paired(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][1]["compensation"] = {
        "kind": "setting_restore",
        "namespace": "secure",
        "key": "x",
        "user_id": 11,
        "previous_value": None,
    }
    _invalid(data, "компенсируется только")


def test_compensation_must_target_same_object(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][1]["compensation"]["package"] = "ru.other.app"
    _invalid(data, "другую цель")


def test_uninstall_cannot_be_forward_action(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    step = data["steps"][1]
    step["action"], step["compensation"] = step["compensation"], step["action"]
    _invalid(data, "не может быть прямым действием")


def test_actions_for_other_users_rejected(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][1]["action"]["user_id"] = 10
    data["steps"][1]["compensation"]["user_id"] = 10
    _invalid(data, "для пользователя")


def test_global_setting_has_no_user(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][0]["action"]["namespace"] = "global"
    _invalid(data, "global-настройки")


def test_canary_steps_go_first(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][3]["canary"] = True
    _invalid(data, "canary")


def test_step_numbers_are_contiguous(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][3]["seq"] = 7
    _invalid(data, "подряд")


def test_file_push_restricted_to_user_storage(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    data["steps"][1] = _step(
        2,
        "push-font",
        {
            "kind": "file_push",
            "remote_path": "/system/fonts/x.ttf",
            "sha256": APK,
            "size_bytes": 10,
        },
        {"kind": "file_remove", "remote_path": "/system/fonts/x.ttf"},
    )
    _invalid(data, "remote_path")


def test_manifest_bound_to_vehicle_and_profile(manifest: RollbackManifest) -> None:
    with pytest.raises(ValueError, match="паспорт изменился"):
        manifest.check_against_profile(make_profile(**{"fonts.font_files_checked": 13}))


def test_hiding_protected_package_refused(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    for side in ("action", "compensation"):
        data["steps"][2][side]["package"] = "com.gac.launcher"
    manifest = RollbackManifest.model_validate(data)
    with pytest.raises(ValueError, match="производителю или Android"):
        manifest.check_against_profile(profile)


def test_wal_roundtrip_and_replay(manifest: RollbackManifest) -> None:
    journal = Journal()
    _apply(journal, 1, *FULL_APPLY)
    _apply(journal, 2, StepState.INTENT_LOGGED, StepState.APPLYING)
    loaded = load_wal_jsonl(journal.text())
    assert not loaded.torn_tail
    assert loaded.records == tuple(journal.records)
    states = manifest.replay(loaded.records)
    assert states == {
        1: StepState.VERIFIED,
        2: StepState.APPLYING,
        3: StepState.PLANNED,
        4: StepState.PLANNED,
    }
    assert [step.seq for step in manifest.rollback_plan(states)] == [2, 1]


def test_torn_last_line_is_dropped(manifest: RollbackManifest) -> None:
    journal = Journal()
    _apply(journal, 1, StepState.INTENT_LOGGED, StepState.APPLYING)
    text = journal.text()
    torn = text + journal.append(1, StepState.APPLIED).to_jsonl()[:40]
    loaded = load_wal_jsonl(torn)
    assert loaded.torn_tail
    assert len(loaded.records) == 2
    assert manifest.replay(loaded.records)[1] is StepState.APPLYING


def test_complete_last_line_without_newline_is_kept() -> None:
    journal = Journal()
    _apply(journal, 1, StepState.INTENT_LOGGED, StepState.APPLYING)
    loaded = load_wal_jsonl(journal.text().rstrip("\n"))
    assert not loaded.torn_tail
    assert len(loaded.records) == 2


def test_damaged_middle_line_is_fatal() -> None:
    journal = Journal()
    _apply(journal, 1, StepState.INTENT_LOGGED, StepState.APPLYING, StepState.APPLIED)
    lines = journal.text().splitlines(keepends=True)
    lines[1] = lines[1][:30] + "\n"
    with pytest.raises(WalIntegrityError, match="строка 2"):
        load_wal_jsonl("".join(lines))


def test_edited_record_is_detected() -> None:
    journal = Journal()
    _apply(journal, 1, StepState.INTENT_LOGGED, StepState.APPLYING, StepState.FAILED)
    lines = journal.text().splitlines(keepends=True)
    record = json.loads(lines[2])
    record["state"] = "verified"
    lines[2] = json.dumps(record) + "\n"
    with pytest.raises(WalIntegrityError, match="изменена"):
        load_wal_jsonl("".join(lines))


def test_removed_record_breaks_chain(manifest: RollbackManifest) -> None:
    journal = Journal()
    _apply(journal, 1, *FULL_APPLY)
    records = list(journal.records)
    del records[1]
    with pytest.raises(WalIntegrityError, match="ожидалась запись 2"):
        manifest.replay(records)


def test_resealed_forgery_breaks_chain(manifest: RollbackManifest) -> None:
    journal = Journal()
    _apply(journal, 1, StepState.INTENT_LOGGED, StepState.APPLYING)
    forged_body = journal.records[1].model_dump(exclude={"record_sha256"})
    forged_body["prev_record_sha256"] = "d" * 64
    forged = WalRecord.seal(WalRecordBody.model_validate(forged_body))
    with pytest.raises(WalIntegrityError, match="цепочка"):
        manifest.replay([journal.records[0], forged])


def test_illegal_transition_rejected(manifest: RollbackManifest) -> None:
    journal = Journal()
    journal.append(1, StepState.APPLIED)
    with pytest.raises(WalIntegrityError, match="недопустимый переход"):
        manifest.replay(journal.records)


def test_records_from_other_manifest_rejected(
    manifest: RollbackManifest, profile: VehicleProfile
) -> None:
    data = manifest_data(profile)
    data["manifest_id"] = "11111111-2222-4333-8444-555555555555"
    other = RollbackManifest.model_validate(data)
    journal = Journal()
    journal.append(1, StepState.INTENT_LOGGED)
    with pytest.raises(WalIntegrityError, match="другого манифеста"):
        other.replay(journal.records)
    assert manifest.replay(journal.records)[1] is StepState.INTENT_LOGGED


def test_rollback_is_idempotent_after_crash(manifest: RollbackManifest) -> None:
    journal = Journal()
    for seq in (1, 2, 3):
        _apply(journal, seq, *FULL_APPLY)
    _apply(journal, 4, StepState.INTENT_LOGGED, StepState.APPLYING, StepState.FAILED)

    # Откат: шаг 4 компенсирован, на шаге 3 ноутбук выключился посреди компенсации.
    _apply(journal, 4, StepState.COMPENSATING, StepState.COMPENSATED)
    journal.append(3, StepState.COMPENSATING)
    states = manifest.replay(load_wal_jsonl(journal.text()).records)
    plan = manifest.rollback_plan(states)
    assert [step.seq for step in plan] == [3, 2, 1]

    # Повторный запуск отката: тот же шаг снова в COMPENSATING, затем завершение.
    _apply(journal, 3, StepState.COMPENSATING, StepState.COMPENSATED)
    for seq in (2, 1):
        _apply(journal, seq, StepState.COMPENSATING, StepState.COMPENSATED)
    final = manifest.replay(load_wal_jsonl(journal.text()).records)
    assert set(final.values()) == {StepState.COMPENSATED}
    assert manifest.rollback_plan(final) == ()


def test_compensated_step_cannot_restart(manifest: RollbackManifest) -> None:
    journal = Journal()
    _apply(journal, 1, StepState.INTENT_LOGGED, StepState.COMPENSATING, StepState.COMPENSATED)
    journal.append(1, StepState.APPLYING)
    with pytest.raises(WalIntegrityError, match="недопустимый переход"):
        manifest.replay(journal.records)


def test_first_record_has_no_previous_hash() -> None:
    with pytest.raises(ValidationError, match="кроме первой"):
        WalRecordBody(
            manifest_id=MANIFEST_ID,
            record_seq=1,
            step_seq=1,
            state=StepState.INTENT_LOGGED,
            at=NOW,
            prev_record_sha256="e" * 64,
        )


def test_manifest_data_is_not_mutated_by_validation(profile: VehicleProfile) -> None:
    data = manifest_data(profile)
    snapshot = copy.deepcopy(data)
    RollbackManifest.model_validate(data)
    assert data == snapshot
