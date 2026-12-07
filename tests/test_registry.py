from __future__ import annotations

import sqlite3
from collections.abc import Iterator
from pathlib import Path

import pytest

from bz3x_studio.contracts.vehicle_profile import LocalizationLevel, VehicleProfile
from bz3x_studio.identity import vehicle_key_for_vin
from bz3x_studio.registry import (
    BackupBuildMismatch,
    BackupVehicleMismatch,
    FactoryOriginalExists,
    MergeReport,
    RegistryError,
    VehicleIdentityMismatch,
    VehicleRegistry,
    VisitStateError,
)
from tests.conftest import FINGERPRINT, FINGERPRINT_NEWER, VIN_A, VIN_B, make_profile


@pytest.fixture
def registry(tmp_path: Path) -> Iterator[VehicleRegistry]:
    with VehicleRegistry.open(tmp_path / "registry.sqlite3") as opened:
        yield opened


def _register_a(registry: VehicleRegistry) -> str:
    vehicle = registry.register_vehicle(
        VIN_A,
        model_name="Toyota bZ3X",
        model_year=2025,
        color="белый",
        owner_name="Тестовый Владелец",
    )
    return vehicle.vehicle_key


def _newer_profile() -> VehicleProfile:
    return make_profile(
        **{
            "build.fingerprint": FINGERPRINT_NEWER,
            "build.build_id": "TQ3A.230901.002",
            "build.incremental": "1740787200",
            "build.build_date_utc": 1740787200,
        }
    )


def _backup(registry: VehicleRegistry, visit_id: str, kind: str, name: str) -> str:
    backup = registry.register_backup(
        visit_id=visit_id,
        kind=kind,  # type: ignore[arg-type]
        content="state_snapshot",
        archive_relpath=f"vehicles/x/{name}.tar.zst",
        index_sha256="f" * 64,
        size_bytes=1024,
    )
    return backup.backup_id


def test_schema_created_once(tmp_path: Path) -> None:
    path = tmp_path / "r.sqlite3"
    with VehicleRegistry.open(path) as first:
        assert first.schema_version() == 1
    with VehicleRegistry.open(path) as second:
        assert second.schema_version() == 1
        mode = second._conn.execute("PRAGMA journal_mode").fetchone()[0]
        assert mode == "wal"


def test_register_is_idempotent(registry: VehicleRegistry) -> None:
    key = _register_a(registry)
    assert key == vehicle_key_for_vin(VIN_A)
    again = registry.register_vehicle(VIN_A.lower(), model_name="Toyota bZ3X")
    assert again.vehicle_key == key
    assert again.owner_name == "Тестовый Владелец"
    assert len(registry.list_vehicles()) == 1


def test_register_conflict_requires_explicit_update(registry: VehicleRegistry) -> None:
    key = _register_a(registry)
    with pytest.raises(RegistryError, match="color"):
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X", color="чёрный")
    updated = registry.update_vehicle_details(key, color="чёрный")
    assert updated.color == "чёрный"
    assert updated.owner_name == "Тестовый Владелец"


def test_vin_is_immutable_in_database(registry: VehicleRegistry) -> None:
    key = _register_a(registry)
    with pytest.raises(sqlite3.IntegrityError, match="immutable"):
        registry._conn.execute("UPDATE vehicles SET vin = ? WHERE vehicle_key = ?", (VIN_B, key))


def test_visit_binds_serial_and_detects_swaps(
    registry: VehicleRegistry, profile: VehicleProfile
) -> None:
    key = _register_a(registry)
    visit = registry.start_visit(profile, operator="Оператор 1")
    vehicle = registry.get_vehicle(key)
    assert vehicle is not None
    assert vehicle.device_serial == "HU0001"
    assert registry.identify(VIN_A, "HU0001") == vehicle
    with pytest.raises(VehicleIdentityMismatch, match="другим головным"):
        registry.identify(VIN_A, "HU9999")
    registry.register_vehicle(VIN_B, model_name="Toyota bZ3X")
    with pytest.raises(VehicleIdentityMismatch, match="другим автомобилем"):
        registry.identify(VIN_B, "HU0001")
    assert visit.status == "open"


def test_serial_rebind_needs_reason(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    key = _register_a(registry)
    registry.start_visit(profile, operator="Оператор 1")
    with pytest.raises(sqlite3.IntegrityError, match="rebind"):
        registry._conn.execute(
            "UPDATE vehicles SET device_serial = 'HU0002' WHERE vehicle_key = ?", (key,)
        )
    rebound = registry.rebind_device_serial(key, "HU0002", "замена ГУ по гарантии, заказ-наряд 77")
    assert rebound.device_serial == "HU0002"


def test_one_open_visit_per_vehicle(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    _register_a(registry)
    registry.start_visit(profile, operator="Оператор 1")
    with pytest.raises(VisitStateError, match="незакрытый"):
        registry.start_visit(profile, operator="Оператор 2")


def test_unregistered_vehicle_cannot_start_visit(
    registry: VehicleRegistry, profile: VehicleProfile
) -> None:
    with pytest.raises(RegistryError, match="не зарегистрирован"):
        registry.start_visit(profile, operator="Оператор 1")


def test_finish_requires_pdi(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    _register_a(registry)
    visit = registry.start_visit(profile, operator="Оператор 1")
    with pytest.raises(VisitStateError, match="PDI"):
        registry.finish_visit(visit.visit_id, status="completed", pdi_status="failed")
    closed = registry.finish_visit(
        visit.visit_id,
        status="completed",
        pdi_status="passed",
        localization_level=LocalizationLevel.L1A,
        localization_package="ru-pack-2026.12.1",
        assistant_version="0.4.0",
    )
    assert closed.status == "completed"
    assert closed.finished_at is not None
    with pytest.raises(VisitStateError, match="уже закрыт"):
        registry.finish_visit(visit.visit_id, status="aborted", pdi_status="failed")
    with pytest.raises(sqlite3.IntegrityError, match="closed"):
        registry._conn.execute(
            "UPDATE visits SET operator = 'x' WHERE visit_id = ?", (visit.visit_id,)
        )
    with pytest.raises(sqlite3.IntegrityError, match="append-only"):
        registry._conn.execute("DELETE FROM visits WHERE visit_id = ?", (visit.visit_id,))


def test_history_keeps_every_visit(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    key = _register_a(registry)
    first = registry.start_visit(profile, operator="Оператор 1")
    registry.finish_visit(first.visit_id, status="aborted", pdi_status="not_started")
    second = registry.start_visit(_newer_profile(), operator="Оператор 1")
    history = registry.history(key)
    assert [visit.visit_id for visit in history] == [first.visit_id, second.visit_id]
    assert registry.build(history[1].build_row_id).fingerprint == FINGERPRINT_NEWER


def test_reflash_to_older_build_is_recorded_not_blocked(registry: VehicleRegistry) -> None:
    """Перепрошивка на более старую сборку (русская 16.08_R) не останавливает работу с машиной."""
    key = _register_a(registry)
    newer = _newer_profile()
    visit = registry.start_visit(newer, operator="Оператор 1")
    registry.finish_visit(visit.visit_id, status="aborted", pdi_status="not_started")
    older = make_profile()
    assert registry.newer_build(key, older.build) == FINGERPRINT_NEWER
    assert registry.newer_build(key, newer.build) is None
    second = registry.start_visit(older, operator="Оператор 1")
    assert registry.history(key)[-1].visit_id == second.visit_id


def test_factory_original_written_once(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    key = _register_a(registry)
    visit = registry.start_visit(profile, operator="Оператор 1")
    backup_id = _backup(registry, visit.visit_id, "FACTORY_ORIGINAL", "factory")
    with pytest.raises(FactoryOriginalExists):
        _backup(registry, visit.visit_id, "FACTORY_ORIGINAL", "factory-2")
    original = registry.factory_original(key)
    assert original is not None
    assert original.backup_id == backup_id
    with pytest.raises(sqlite3.IntegrityError, match="immutable"):
        registry._conn.execute("DELETE FROM backups WHERE backup_id = ?", (backup_id,))


def test_backup_restore_guard(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    key = _register_a(registry)
    visit = registry.start_visit(profile, operator="Оператор 1")
    backup_id = _backup(registry, visit.visit_id, "PRE_VISIT", "pre")
    assert registry.backup_for_restore(backup_id, vehicle_key=key, fingerprint=FINGERPRINT)
    with pytest.raises(BackupVehicleMismatch):
        registry.backup_for_restore(
            backup_id, vehicle_key=vehicle_key_for_vin(VIN_B), fingerprint=FINGERPRINT
        )
    with pytest.raises(BackupBuildMismatch):
        registry.backup_for_restore(backup_id, vehicle_key=key, fingerprint=FINGERPRINT_NEWER)


def test_backup_only_for_open_visit(registry: VehicleRegistry, profile: VehicleProfile) -> None:
    _register_a(registry)
    visit = registry.start_visit(profile, operator="Оператор 1")
    registry.finish_visit(visit.visit_id, status="aborted", pdi_status="not_started")
    with pytest.raises(VisitStateError, match="открытому"):
        _backup(registry, visit.visit_id, "PRE_VISIT", "late")


def test_export_and_import(tmp_path: Path, profile: VehicleProfile) -> None:
    source = tmp_path / "pc" / "registry.sqlite3"
    with VehicleRegistry.open(source) as registry:
        key = _register_a(registry)
        registry.start_visit(profile, operator="Оператор 1")
        exported = registry.export_copy(tmp_path / "флешка с пробелом #1" / "registry.sqlite3")
        with pytest.raises(RegistryError, match="уже существует"):
            registry.export_copy(exported)
    target = tmp_path / "laptop" / "registry.sqlite3"
    with VehicleRegistry.import_copy(exported, target) as imported:
        assert [v.vehicle_key for v in imported.list_vehicles()] == [key]
        assert len(imported.history(key)) == 1
        assert imported.schema_version() == 1
    with pytest.raises(RegistryError, match="поверх"):
        VehicleRegistry.import_copy(exported, target)


def test_import_missing_file(tmp_path: Path) -> None:
    with pytest.raises(RegistryError, match="не найден"):
        VehicleRegistry.import_copy(tmp_path / "nope.sqlite3", tmp_path / "new.sqlite3")


def test_transfer_copy_leaves_no_sqlite_side_files(tmp_path: Path) -> None:
    """Флешка с выгрузкой остаётся чистой: ни -wal, ни -shm после выгрузки и приёма."""
    with VehicleRegistry.open(tmp_path / "pc" / "registry.sqlite3") as registry:
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X")
        exported = registry.export_copy(tmp_path / "usb" / "registry-20261206-0316.sqlite3")
    target = tmp_path / "laptop" / "registry.sqlite3"
    with VehicleRegistry.import_copy(exported, target) as imported:
        assert len(imported.list_vehicles()) == 1
    assert [path.name for path in exported.parent.iterdir()] == [exported.name]


def test_merge_adds_new_cars_and_keeps_laptop_history(tmp_path: Path) -> None:
    """Повторный перенос: новая машина с ПК дописывается, история ноутбука не теряется."""
    pc = tmp_path / "pc" / "registry.sqlite3"
    with VehicleRegistry.open(pc) as registry:
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X")
        first = registry.export_copy(tmp_path / "usb" / "registry-1.sqlite3")
    laptop = tmp_path / "laptop" / "registry.sqlite3"
    VehicleRegistry.import_copy(first, laptop).close()
    key_a = vehicle_key_for_vin(VIN_A)
    with VehicleRegistry.open(laptop) as registry:
        registry.bind_device_serial(key_a, "HU-A")
        registry.record_build(key_a, _newer_profile().build)

    with VehicleRegistry.open(pc) as registry:
        registry.update_vehicle_details(key_a, owner_name="Иванов И. И.", color="белый")
        registry.register_vehicle(VIN_B, model_name="Toyota bZ3X", model_year=2025)
        registry.record_build(vehicle_key_for_vin(VIN_B), make_profile().build)
        second = registry.export_copy(tmp_path / "usb" / "registry-2.sqlite3")

    with VehicleRegistry.open(laptop) as registry:
        report = registry.merge_from(second)
        assert report.added == (VIN_B,)
        assert report.filled == (VIN_A,)
        assert report.conflicts == ()
        assert report.builds_added == 1
        car_a = registry.get_vehicle(key_a)
        assert car_a is not None
        assert car_a.device_serial == "HU-A"
        assert car_a.owner_name == "Иванов И. И."
        assert len(registry.list_vehicles()) == 2
        again = registry.merge_from(second)
        assert again == MergeReport((), (), (), 0)
    assert sorted(path.name for path in second.parent.iterdir()) == [
        "registry-1.sqlite3",
        second.name,
    ]


def test_merge_reports_conflicts_and_keeps_laptop_data(tmp_path: Path) -> None:
    pc = tmp_path / "pc" / "registry.sqlite3"
    with VehicleRegistry.open(pc) as registry:
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X", owner_name="Петров")
        export = registry.export_copy(tmp_path / "usb" / "registry.sqlite3")
    with VehicleRegistry.open(tmp_path / "laptop" / "registry.sqlite3") as registry:
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X", owner_name="Сидоров")
        report = registry.merge_from(export)
        assert report.conflicts == (VIN_A,)
        assert report.filled == ()
        car = registry.get_vehicle(vehicle_key_for_vin(VIN_A))
        assert car is not None
        assert car.owner_name == "Сидоров"


def test_merge_rejects_damaged_file(tmp_path: Path) -> None:
    junk = tmp_path / "registry-broken.sqlite3"
    junk.write_bytes(b"not a database" * 100)
    with (
        VehicleRegistry.open(tmp_path / "laptop" / "registry.sqlite3") as registry,
        pytest.raises(RegistryError, match="не читается"),
    ):
        registry.merge_from(junk)
