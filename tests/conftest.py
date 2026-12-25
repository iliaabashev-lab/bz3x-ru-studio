"""Общие фабрики тестов.

VIN в тестах синтетические: настоящие VIN клиентов в репозиторий не попадают.
"""

from __future__ import annotations

import copy
import tempfile
from collections.abc import Callable, Iterator
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import pytest

from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.contracts.vhal import StandardProperty, VehicleGear
from bz3x_studio.identity import vin_check_digit

NOW = datetime(2026, 12, 6, 10, 0, tzinfo=UTC)
GIB = 1024**3

# Заглушка DEX-помощника установки для тестов: поддельная машина байты не разбирает,
# ей важно лишь, что файл существует и заливается. Настоящий helper.dex собирает облако.
_FAKE_HELPER_DIR = Path(tempfile.mkdtemp(prefix="bz3x-helper-"))
_FAKE_HELPER_DEX = _FAKE_HELPER_DIR / "helper.dex"
_FAKE_HELPER_DEX.write_bytes(b"dex\n035\x00bz3x-test-helper")


def fake_helper_dex() -> Path:
    """Путь к тестовой заглушке helper.dex (для ActionContext(helper_dex=...))."""
    return _FAKE_HELPER_DEX


def with_check_digit(base: str) -> str:
    """Ставит в позицию 9 верную контрольную цифру (вес позиции 9 равен нулю)."""
    vin = base[:8] + "0" + base[9:]
    return vin[:8] + vin_check_digit(vin) + vin[9:]


VIN_A = with_check_digit("LZZBZ3XR0SG000001")
VIN_B = with_check_digit("LZZBZ3XR0SG000002")
FINGERPRINT = "gac/bz3x_ru/ay502:13/TQ3A.230901.001/1735689600:user/release-keys"
FINGERPRINT_NEWER = "gac/bz3x_ru/ay502:13/TQ3A.230901.002/1740787200:user/release-keys"
VENDOR_12V_PROP = 0x21600102  # группа VENDOR, зона GLOBAL, тип FLOAT

PROBE_IDS = (
    "getprop",
    "pm-users",
    "df-data",
    "cmd-overlay",
    "pm-install",
    "dumpsys-display",
    "fonts",
    "wifi",
    "gnss",
    "vhal-list",
)
ATTESTATION_IDS = ("op-vin", "att-seat", "att-face", "att-key", "att-ready", "att-hide-media")


def _probe(probe_id: str) -> dict[str, Any]:
    return {
        "probe_id": probe_id,
        "argv": ["adb", "shell", probe_id],
        "exit_code": 0,
        "stdout_sha256": "a" * 64,
        "captured_at": NOW.isoformat(),
        "duration_ms": 120,
    }


def _attestation(attestation_id: str) -> dict[str, Any]:
    return {
        "attestation_id": attestation_id,
        "statement": "Проверено оператором в боксе",
        "result": "passed",
        "operator": "Оператор 1",
        "at": NOW.isoformat(),
    }


def profile_data() -> dict[str, Any]:
    """Паспорт машины, у которой нет ни одного запрета на запись."""
    return {
        "profile_id": "6f1c1f9e-8c1c-4c7e-9d0a-3c1b2a4d5e6f",
        "tool_version": "0.1.0",
        "captured_at": NOW.isoformat(),
        "identity": {
            "evidence": ["op-vin", "getprop"],
            "vin": VIN_A,
            "vin_source": "operator_document",
            "device_serial": "HU0001",
            "model_designation": "EG10",
        },
        "build": {
            "evidence": ["getprop"],
            "fingerprint": FINGERPRINT,
            "build_id": "TQ3A.230901.001",
            "incremental": "1735689600",
            "display_id": "TQ3A.230901.001 release-keys",
            "release": "13",
            "sdk_int": 33,
            "security_patch": "2025-06-05",
            "build_date_utc": 1735689600,
            "build_type": "user",
            "build_tags": "release-keys",
            "oem_branch": "ay502",
        },
        "slots": {
            "evidence": ["getprop"],
            "ab_update": True,
            "current_slot": "_a",
            "ota_state": "none",
            "ota_auto_update_disabled": True,
            "inactive_slot_clean": True,
        },
        "users": {
            "evidence": ["pm-users"],
            "headless_system_user_mode": True,
            "system_user_id": 0,
            "driver_user_id": 11,
            "foreground_user_id": 11,
            "users": [
                {"user_id": 0, "serial_number": 0, "name": "System", "running": True},
                {
                    "user_id": 11,
                    "serial_number": 11,
                    "name": "Driver",
                    "flags": ["FULL", "ADMIN"],
                    "running": True,
                },
            ],
        },
        "owner_data": {
            "seat_memory_attestation": "att-seat",
            "face_id_attestation": "att-face",
            "key_binding_attestation": "att-key",
        },
        "storage": {
            "evidence": ["df-data"],
            "data_total_bytes": 64 * GIB,
            "data_free_bytes": 20 * GIB,
            "planned_install_bytes": 2 * GIB,
        },
        "security": {
            "evidence": ["getprop"],
            "verified_boot_state": "green",
            "bootloader_locked": True,
            "verity_enabled": True,
            "selinux": "Enforcing",
            "debuggable": False,
            "adb_shell_uid": 2000,
            "root_available": False,
        },
        "overlays": {
            "evidence": ["cmd-overlay"],
            "overlay_manager_cmd": "available",
            "fabricated_overlays": "available",
            "fabricated_string_values": "available",
        },
        "installer": {
            "evidence": ["pm-install"],
            "policy": "open",
            "session_install": "available",
            "split_apk": "available",
            "install_to_driver_user": "available",
        },
        "localization_level": "1A",
        "displays": {
            "evidence": ["dumpsys-display"],
            "android_displays": [
                {
                    "display_id": 0,
                    "role": "center",
                    "width_px": 2560,
                    "height_px": 1440,
                    "density_dpi": 200,
                    "physical_diagonal_in": 14.6,
                },
                {
                    "display_id": 2,
                    "role": "cluster",
                    "width_px": 1920,
                    "height_px": 720,
                    "density_dpi": 160,
                    "physical_diagonal_in": 8.8,
                },
            ],
            "cluster_domain": "android",
        },
        "packages": [
            {
                "name": "com.example.media",
                "version_code": 5,
                "system": False,
                "enabled_for_driver": True,
                "category": "media",
                "hide_policy": "hideable_confirmed",
                "hide_confirmation": "att-hide-media",
            },
            {
                "name": "com.gac.launcher",
                "version_code": 1,
                "system": True,
                "enabled_for_driver": True,
                "category": "system",
            },
        ],
        "oem_capabilities": {
            "vhal_properties": [
                {
                    "prop_id": int(StandardProperty.HVAC_POWER_ON),
                    "access": "read_write",
                    "change_mode": "on_change",
                    "value_type": "BOOLEAN",
                    "area_ids": [117],
                },
                {
                    "prop_id": int(StandardProperty.PERF_VEHICLE_SPEED),
                    "access": "read",
                    "change_mode": "continuous",
                    "value_type": "FLOAT",
                },
                {
                    "prop_id": VENDOR_12V_PROP,
                    "access": "read",
                    "change_mode": "continuous",
                    "value_type": "FLOAT",
                },
            ],
            "services": [{"name": "vendor.gac.vehicle@1.0::IVehicleExt/default"}],
            "bindings": [
                {
                    "evidence": ["vhal-list"],
                    "capability": "hvac_power",
                    "kind": "vhal_standard",
                    "prop_id": int(StandardProperty.HVAC_POWER_ON),
                    "area_ids": [117],
                    "writable": True,
                },
                {
                    "evidence": ["vhal-list"],
                    "capability": "battery_12v_voltage",
                    "kind": "vhal_vendor",
                    "prop_id": VENDOR_12V_PROP,
                    "writable": False,
                },
                {
                    "evidence": ["vhal-list"],
                    "capability": "steering_wheel_keys",
                    "kind": "oem_service",
                    "service_name": "vendor.gac.vehicle@1.0::IVehicleExt/default",
                    "writable": False,
                },
            ],
        },
        "fonts": {"evidence": ["fonts"], "cyrillic_coverage": "full", "font_files_checked": 12},
        "network": {
            "evidence": ["wifi"],
            "wifi_hardware": True,
            "wifi_connected": True,
            "captive_portal_mode": 1,
            "captive_portal_https_url": "https://connectivitycheck.gstatic.com/generate_204",
        },
        "gps": {
            "evidence": ["gnss"],
            "gnss_present": True,
            "has_fix": True,
            "reported_datum": "wgs84",
            "offset_from_reference_m": 3.5,
        },
        "power": {
            "evidence": ["vhal-list"],
            "voltage_source": "vhal_vendor",
            "voltage_12v": 13.8,
            "ignition": 4,
            "gear": int(VehicleGear.PARK),
            "parking_brake_on": True,
            "ready_attestation": "att-ready",
        },
        "probes": [_probe(probe_id) for probe_id in PROBE_IDS],
        "attestations": [_attestation(item) for item in ATTESTATION_IDS],
    }


def set_path(data: dict[str, Any], dotted: str, value: Any) -> None:
    """set_path(d, "power.voltage_12v", 12.0): меняет вложенное поле словаря."""
    keys = dotted.split(".")
    node: Any = data
    for key in keys[:-1]:
        node = node[int(key)] if isinstance(node, list) else node[key]
    last = keys[-1]
    if isinstance(node, list):
        node[int(last)] = value
    else:
        node[last] = value


def make_profile(**changes: Any) -> VehicleProfile:
    """make_profile(**{"power.voltage_12v": 12.0}) -> валидированный паспорт."""
    data = copy.deepcopy(profile_data())
    for dotted, value in changes.items():
        set_path(data, dotted, value)
    return VehicleProfile.model_validate(data)


def attestation_result(profile_dict: dict[str, Any], attestation_id: str, result: str) -> None:
    for item in profile_dict["attestations"]:
        if item["attestation_id"] == attestation_id:
            item["result"] = result
            return
    raise KeyError(attestation_id)


@pytest.fixture
def profile() -> VehicleProfile:
    return make_profile()


@pytest.fixture
def profile_factory() -> Callable[..., VehicleProfile]:
    return make_profile


@pytest.fixture
def data_home(tmp_path_factory: pytest.TempPathFactory) -> Path:
    """Короткая латинская папка данных: программа отвергает длинные пути."""
    return tmp_path_factory.mktemp("h")


@pytest.fixture
def bundle(data_home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Iterator[Path]:
    """Папка переноса для кнопки 3 (tests/visit_kit.py); возвращает папку данных.

    Непредвиденный сбой программа превращает в понятный текст и файл crash-*.txt; в тестах
    такой файл означает ошибку в коде, даже если код выхода совпал с ожидаемым.
    """
    from tests.visit_kit import make_bundle

    yield make_bundle(data_home, tmp_path, monkeypatch)
    crashes = [path.read_text(encoding="utf-8") for path in tmp_path.rglob("crash-*.txt")]
    assert not crashes, crashes[0]
