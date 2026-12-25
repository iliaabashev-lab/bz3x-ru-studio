from __future__ import annotations

import copy
from typing import Any

import pytest
from pydantic import ValidationError

from bz3x_studio.contracts.vehicle_profile import (
    CapabilityState,
    ClusterScenario,
    LocalizationLevel,
    OverlayCapabilities,
    SecurityStatus,
    VehicleCapability,
    VehicleProfile,
    allowed_localization_levels,
    is_protected_package_name,
    recommended_localization_level,
)
from bz3x_studio.identity import vehicle_key_for_vin
from tests.conftest import (
    GIB,
    VIN_A,
    attestation_result,
    make_profile,
    profile_data,
    set_path,
)


def _invalid(data: dict[str, Any], match: str) -> None:
    with pytest.raises(ValidationError, match=match):
        VehicleProfile.model_validate(data)


def _changed(**changes: Any) -> dict[str, Any]:
    data = copy.deepcopy(profile_data())
    for dotted, value in changes.items():
        set_path(data, dotted, value)
    return data


def test_valid_profile(profile: VehicleProfile) -> None:
    assert profile.vehicle_key == vehicle_key_for_vin(VIN_A)
    assert profile.identity.vin_check_digit_ok
    assert profile.displays.scenario is ClusterScenario.A_ANDROID_DISPLAY
    assert profile.displays.center.width_px == 2560
    assert profile.users.driver.name == "Driver"
    assert profile.oem_capabilities.binding(VehicleCapability.HVAC_POWER) is not None
    assert profile.oem_capabilities.binding(VehicleCapability.WINDOW_POSITION) is None
    assert profile.write_blockers() == []


def test_json_roundtrip_and_digest(profile: VehicleProfile) -> None:
    again = VehicleProfile.model_validate_json(profile.model_dump_json())
    assert again == profile
    assert again.digest() == profile.digest()
    assert make_profile(**{"storage.data_free_bytes": 19 * GIB}).digest() != profile.digest()


def test_profile_is_immutable(profile: VehicleProfile) -> None:
    with pytest.raises(ValidationError):
        profile.localization_level = LocalizationLevel.L1B  # type: ignore[misc]


def test_extra_fields_forbidden() -> None:
    data = profile_data()
    data["power"]["note"] = "лишнее"
    _invalid(data, "Extra inputs")


def test_unknown_evidence_rejected() -> None:
    _invalid(_changed(**{"fonts.evidence": ["no-such-probe"]}), "неизвестные источники")


def test_binding_evidence_checked() -> None:
    _invalid(
        _changed(**{"oem_capabilities.bindings.0.evidence": ["ghost"]}), "неизвестные источники"
    )


def test_duplicate_probe_ids_rejected() -> None:
    data = profile_data()
    data["probes"].append(copy.deepcopy(data["probes"][0]))
    _invalid(data, "id проб повторяются")


def test_missing_owner_attestation_rejected() -> None:
    _invalid(_changed(**{"owner_data.face_id_attestation": "att-missing"}), "не найдено")


def test_fingerprint_must_match_fields() -> None:
    _invalid(_changed(**{"build.build_type": "userdebug"}), "отпечаток сборки")


def test_headless_driver_cannot_be_system_user() -> None:
    _invalid(
        _changed(**{"users.driver_user_id": 0, "users.foreground_user_id": 0}),
        "не может быть системным",
    )


def test_level_2_requires_root() -> None:
    _invalid(_changed(**{"localization_level": "2"}), "уровень локализации 2 недоступен")


def test_level_1a_requires_fabricated_overlays() -> None:
    data = _changed(
        **{
            "overlays.fabricated_overlays": "blocked",
            "overlays.fabricated_string_values": "blocked",
        }
    )
    _invalid(data, "уровень локализации 1A недоступен")
    data["localization_level"] = "1B"
    VehicleProfile.model_validate(data)


@pytest.mark.parametrize(
    ("root", "locked", "verity", "fabricated", "expected", "allowed"),
    [
        (False, True, True, "available", "1A", {"1A", "1B"}),
        (False, True, True, "blocked", "1B", {"1B"}),
        (True, True, True, "blocked", "2", {"1B", "2"}),
        (True, False, False, "blocked", "3", {"1B", "3"}),
    ],
)
def test_localization_matrix(
    root: bool, locked: bool, verity: bool, fabricated: str, expected: str, allowed: set[str]
) -> None:
    security = SecurityStatus.model_validate(
        {
            "evidence": ["getprop"],
            "verified_boot_state": "green" if locked else "orange",
            "bootloader_locked": locked,
            "verity_enabled": verity,
            "selinux": "Enforcing",
            "debuggable": False,
            "adb_shell_uid": 2000,
            "root_available": root,
        }
    )
    overlays = OverlayCapabilities.model_validate(
        {
            "evidence": ["cmd-overlay"],
            "overlay_manager_cmd": CapabilityState.AVAILABLE,
            "fabricated_overlays": fabricated,
            "fabricated_string_values": "absent",
        }
    )
    assert recommended_localization_level(security, overlays).value == expected
    assert {level.value for level in allowed_localization_levels(security, overlays)} == allowed


def test_orange_boot_state_cannot_be_locked() -> None:
    _invalid(_changed(**{"security.verified_boot_state": "orange"}), "разблокированный")


def test_two_center_displays_rejected() -> None:
    _invalid(_changed(**{"displays.android_displays.1.role": "center"}), "ровно один")


def test_qnx_cluster_cannot_be_android_display() -> None:
    _invalid(_changed(**{"displays.cluster_domain": "qnx"}), "домене QNX")


def test_scenario_b_when_cluster_is_qnx() -> None:
    data = _changed(**{"displays.cluster_domain": "qnx"})
    data["displays"]["android_displays"].pop()
    assert VehicleProfile.model_validate(data).displays.scenario is ClusterScenario.B_QNX_ISOLATED


@pytest.mark.parametrize(
    ("name", "category", "match"),
    [
        ("com.gac.music", "media", "производителя"),
        ("com.toyota.radio", "media", "производителя"),
        ("com.android.music", "media", "производителя"),
        ("com.example.maps", "navigation", "только медиаприложения"),
    ],
)
def test_hide_rules(name: str, category: str, match: str) -> None:
    _invalid(
        _changed(**{"packages.0.name": name, "packages.0.category": category}),
        match,
    )


def test_hide_requires_confirmation() -> None:
    _invalid(_changed(**{"packages.0.hide_confirmation": None}), "подтверждения оператора")


def test_protected_package_names() -> None:
    assert is_protected_package_name("android")
    assert is_protected_package_name("com.qnx.cluster")
    assert is_protected_package_name("vendor.tbox.service")
    assert not is_protected_package_name("ru.yandex.music")


def test_vhal_type_must_match_id() -> None:
    _invalid(_changed(**{"oem_capabilities.vhal_properties.0.value_type": "INT32"}), "по id тип")


def test_writable_binding_needs_writable_property() -> None:
    _invalid(_changed(**{"oem_capabilities.vhal_properties.0.access": "read"}), "только для чтения")


def test_vendor_binding_needs_vendor_group() -> None:
    _invalid(
        _changed(**{"oem_capabilities.bindings.0.kind": "vhal_vendor"}),
        "привязка vendor к свойству группы",
    )


def test_unknown_binding_area_rejected() -> None:
    _invalid(_changed(**{"oem_capabilities.bindings.0.area_ids": [1, 117]}), "не найдены")


def test_voltage_requires_source() -> None:
    _invalid(_changed(**{"power.voltage_source": "none"}), "тогда и только тогда")


def _blockers(data: dict[str, Any]) -> set[str]:
    return {blocker.code for blocker in VehicleProfile.model_validate(data).write_blockers()}


@pytest.mark.parametrize(
    ("changes", "code"),
    [
        ({"slots.ota_state": "pending_reboot"}, "ota_pending"),
        ({"slots.ota_auto_update_disabled": None}, "ota_auto_update"),
        ({"slots.inactive_slot_clean": False}, "inactive_slot"),
        ({"storage.planned_install_bytes": 16 * GIB}, "storage_reserve"),
        ({"power.voltage_source": "none", "power.voltage_12v": None}, "power_source"),
        ({"power.voltage_12v": 12.5}, "voltage_low"),
        ({"power.voltage_12v": 15.1}, "voltage_high"),
        ({"power.gear": 8}, "gear_not_park"),
        ({"power.parking_brake_on": False}, "parking_brake_off"),
        ({"users.foreground_user_id": 0}, "driver_not_foreground"),
    ],
)
def test_write_blockers(changes: dict[str, Any], code: str) -> None:
    assert _blockers(_changed(**changes)) == {code}


def test_reserve_boundary_is_exactly_5_gib() -> None:
    exact = _changed(
        **{"storage.data_free_bytes": 7 * GIB, "storage.planned_install_bytes": 2 * GIB}
    )
    assert _blockers(exact) == set()
    short = _changed(
        **{"storage.data_free_bytes": 7 * GIB - 1, "storage.planned_install_bytes": 2 * GIB}
    )
    assert _blockers(short) == {"storage_reserve"}


def test_failed_attestations_block_writes() -> None:
    data = profile_data()
    attestation_result(data, "att-ready", "failed")
    attestation_result(data, "att-face", "failed")
    assert _blockers(data) == {"not_ready"}
    assert len(VehicleProfile.model_validate(data).broken_before()) == 1


def test_not_applicable_owner_check_does_not_block() -> None:
    data = profile_data()
    attestation_result(data, "att-face", "not_applicable")
    assert _blockers(data) == set()
