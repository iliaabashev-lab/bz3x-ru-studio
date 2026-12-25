"""Заводской архив: снимок состояния, докачка после обрыва, целостность, неизменность."""

from __future__ import annotations

from pathlib import Path

import pytest

from bz3x_studio.backup.factory import (
    INDEX_FILE,
    PARTIAL_SUFFIX,
    BackupError,
    BackupOutcome,
    ensure_snapshot,
    snapshot_items,
    take_snapshot,
    verify_snapshot,
)
from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.identity import vehicle_key_for_vin
from bz3x_studio.registry import VehicleRegistry
from tests.conftest import VIN_A, make_profile
from tests.fake_car import FakeCar

MEDIA = "com.example.media"


def quiet(_: str) -> None:
    return None


@pytest.fixture
def registry(tmp_path: Path) -> VehicleRegistry:
    store = VehicleRegistry.open(tmp_path / "registry.sqlite3")
    store.register_vehicle(VIN_A, model_name="Toyota bZ3X")
    return store


def snapshot(
    car: FakeCar, registry: VehicleRegistry, root: Path, profile: VehicleProfile
) -> BackupOutcome:
    visits = [v for v in registry.history(profile.vehicle_key) if v.status == "open"]
    visit = visits[0] if visits else registry.start_visit(profile, "Оператор")
    return ensure_snapshot(
        car,
        registry,
        data_root=root,
        vehicle_dir=root / "vehicles" / profile.vehicle_key,
        profile=profile,
        visit_id=visit.visit_id,
        kind="FACTORY_ORIGINAL",
        packages=[MEDIA],
        notify=quiet,
    )


def test_items_cover_every_user_and_hidden_packages() -> None:
    names = {item.name for item in snapshot_items([0, 11], 11, [MEDIA])}
    assert {"settings_global", "settings_secure_u11", "settings_system_u0"} <= names
    assert {"packages_all_u11", "packages_disabled_u11", f"package_{MEDIA}"} <= names


def test_factory_original_is_taken_once_and_checked(
    tmp_path: Path, registry: VehicleRegistry
) -> None:
    car = FakeCar()
    car.install(MEDIA, 0, 11)
    profile = make_profile()
    first = snapshot(car, registry, tmp_path, profile)
    assert first.created
    folder = tmp_path / first.backup.archive_relpath
    assert (folder / INDEX_FILE).is_file()
    assert verify_snapshot(folder, first.backup.index_sha256) == []
    assert car.writes() == [], "архив только читает машину"
    assert registry.factory_original(vehicle_key_for_vin(VIN_A)) is not None

    again = snapshot(car, registry, tmp_path, profile)
    assert not again.created
    assert again.backup.backup_id == first.backup.backup_id

    (folder / "items" / "settings_global.txt").write_text("подмена", encoding="utf-8")
    with pytest.raises(BackupError, match="повреждён"):
        snapshot(car, registry, tmp_path, profile)


def test_lost_link_leaves_partial_and_resume_reads_only_rest(
    tmp_path: Path, registry: VehicleRegistry
) -> None:
    car = FakeCar()
    car.install(MEDIA, 0, 11)
    profile = make_profile()
    car.lose_link_before = "settings --user 11 list secure"
    with pytest.raises(BackupError, match="Связь с машиной пропала"):
        snapshot(car, registry, tmp_path, profile)
    backups = tmp_path / "vehicles" / profile.vehicle_key / "backups"
    partial = backups / ("FACTORY_ORIGINAL" + PARTIAL_SUFFIX)
    assert partial.is_dir()
    car.lose_link_before = None
    car.link_lost = False
    car.log.clear()
    result = snapshot(car, registry, tmp_path, profile)
    assert result.created
    assert ("getprop",) not in car.log, "уже снятое не читается повторно"
    assert not partial.exists()


def test_required_part_refused_stops_backup(tmp_path: Path, registry: VehicleRegistry) -> None:
    car = FakeCar()
    car.fail["settings --user 11 list secure"] = "java.lang.SecurityException: denied"
    with pytest.raises(BackupError, match="Обязательная часть"):
        snapshot(car, registry, tmp_path, make_profile())


def test_partial_from_other_car_is_not_mixed(tmp_path: Path) -> None:
    car = FakeCar()
    car.install(MEDIA, 0, 11)
    items = snapshot_items([0, 11], 11, [])
    destination = tmp_path / "FACTORY_ORIGINAL"
    car.lose_link_before = "settings --user 11 list secure"
    header: dict[str, object] = {"device_serial": "HU0001"}
    with pytest.raises(BackupError):
        take_snapshot(
            car, destination, kind="FACTORY_ORIGINAL", header=header, items=items, notify=quiet
        )
    car.lose_link_before = None
    car.link_lost = False
    said: list[str] = []
    result = take_snapshot(
        car,
        destination,
        kind="FACTORY_ORIGINAL",
        header={"device_serial": "HU0002"},
        items=items,
        notify=said.append,
    )
    assert verify_snapshot(destination, result.index_sha256) == []
    assert any("не от этой машины" in line for line in said)
    aside = tmp_path / f"FACTORY_ORIGINAL{PARTIAL_SUFFIX}.other-1"
    assert (aside / "meta.json").is_file(), "чужая часть отложена, а не удалена"


def test_empty_required_part_is_not_a_backup(tmp_path: Path, registry: VehicleRegistry) -> None:
    car = FakeCar()
    car.settings = {key: value for key, value in car.settings.items() if key[0] != "secure"}
    with pytest.raises(BackupError, match="снимка пустая"):
        snapshot(car, registry, tmp_path, make_profile())


def test_snapshot_without_registry_record_is_adopted(tmp_path: Path) -> None:
    """Ноутбук погас между снимком и записью в реестр: второй раз машина не читается."""
    car = FakeCar()
    car.install(MEDIA, 0, 11)
    profile = make_profile()
    first = VehicleRegistry.open(tmp_path / "first.sqlite3")
    first.register_vehicle(VIN_A, model_name="Toyota bZ3X")
    taken = snapshot(car, first, tmp_path, profile)
    car.log.clear()
    second = VehicleRegistry.open(tmp_path / "second.sqlite3")
    second.register_vehicle(VIN_A, model_name="Toyota bZ3X")
    again = snapshot(car, second, tmp_path, profile)
    assert again.backup.index_sha256 == taken.backup.index_sha256
    assert ("getprop",) not in car.log
