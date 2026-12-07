from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest
from pydantic import ValidationError

from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.twin.catalog import image_abi_for_host, load_catalog
from bz3x_studio.twin.profile import (
    ParityMode,
    TwinProfile,
    builtin_profile_names,
    load_twin_profile,
)
from bz3x_studio.twin.render import (
    VERIFIED_HARDWARE_KEYS,
    avd_config,
    emulator_argv,
    twin_environment,
    write_avd,
)


def _profile_dict(**changes: Any) -> dict[str, Any]:
    data = load_twin_profile("parity-user").model_dump(mode="json")
    data.update(changes)
    return data


def test_builtin_profiles() -> None:
    assert builtin_profile_names() == ["parity-a11", "parity-user", "parity-vhal"]
    user = load_twin_profile("parity-user")
    vhal = load_twin_profile("parity-vhal")
    a11 = load_twin_profile("parity-a11")
    assert user.parity_mode is ParityMode.USER_BUILD
    assert not user.vhal_injection
    assert vhal.parity_mode is ParityMode.GUARDED_USERDEBUG
    assert vhal.vhal_injection
    assert user.serial != vhal.serial
    assert {user.adb_server_port, vhal.adb_server_port} == {5038}
    # Та же версия Android, что в машине: API 30, user-сборка, образ закреплён в каталоге SDK.
    assert a11.parity_mode is ParityMode.USER_BUILD
    image = load_catalog().system_image(a11.image, "x86_64")
    assert image.api_level == 30
    assert len(a11.displays) == 1
    assert a11.serial not in {user.serial, vhal.serial}


def test_unknown_profile() -> None:
    with pytest.raises(LookupError, match="parity-user"):
        load_twin_profile("nope")


def test_profile_from_file(tmp_path: Path) -> None:
    source = Path(__file__).resolve().parents[2] / "src" / "bz3x_studio" / "twin" / "profiles"
    path = tmp_path / "custom.toml"
    path.write_text(
        (source / "parity-user.toml")
        .read_text(encoding="utf-8")
        .replace('name = "parity-user"', 'name = "custom"'),
        encoding="utf-8",
    )
    assert load_twin_profile(str(path)).avd_name == "bz3x-custom"


@pytest.mark.parametrize("host_arch", ["x64", "aarch64"])
@pytest.mark.parametrize("name", ["parity-user", "parity-vhal"])
def test_images_are_pinned_for_both_cpu_types(name: str, host_arch: Any) -> None:
    profile = load_twin_profile(name)
    image = load_catalog().system_image(profile.image, image_abi_for_host(host_arch))
    assert image.play_store is (profile.parity_mode is ParityMode.USER_BUILD)
    assert image.api_level == 34


@pytest.mark.parametrize(
    ("host_os", "host_arch"),
    [("windows", "x64"), ("macosx", "x64"), ("macosx", "aarch64"), ("linux", "x64")],
)
def test_tools_are_pinned_for_every_laptop(host_os: Any, host_arch: Any) -> None:
    catalog = load_catalog()
    for sdk_path in ("platform-tools", "emulator"):
        archive = catalog.package(sdk_path).archive_for(host_os, host_arch)
        assert archive.url.startswith("https://dl.google.com/android/repository/")


@pytest.mark.parametrize(
    ("changes", "match"),
    [
        ({"parity_mode": "guarded_userdebug"}, "user-сборка"),
        ({"vhal_injection": True}, "закрыт на user-сборках"),
        ({"adb_server_port": 5037}, "5037"),
        ({"gms_packages": []}, "GMS"),
        ({"console_port": 5555}, "multiple of 2"),
    ],
)
def test_profile_rules(changes: dict[str, Any], match: str) -> None:
    with pytest.raises(ValidationError, match=match):
        TwinProfile.model_validate(_profile_dict(**changes))


def test_center_display_goes_first() -> None:
    data = _profile_dict()
    data["displays"] = list(reversed(data["displays"]))
    with pytest.raises(ValidationError, match="первым"):
        TwinProfile.model_validate(data)


def test_avd_config_uses_only_verified_keys() -> None:
    profile = load_twin_profile("parity-user")
    image = load_catalog().system_image(profile.image, "x86_64")
    config = avd_config(profile, image)
    hardware = {key for key in config if key.startswith(("hw.", "disk.", "fastboot."))}
    assert hardware <= VERIFIED_HARDWARE_KEYS
    assert (
        config["image.sysdir.1"]
        == "system-images/android-34-ext9/android-automotive-playstore/x86_64/"
    )
    assert config["PlayStore.enabled"] == "true"
    assert config["hw.lcd.width"] == "1920"
    assert config["hw.display1.width"] == "1280"
    assert config["fastboot.forceColdBoot"] == "yes"
    assert config["hw.cpu.arch"] == "x86_64"


def test_avd_written_without_avdmanager(tmp_path: Path) -> None:
    profile = load_twin_profile("parity-vhal")
    image = load_catalog().system_image(profile.image, "arm64-v8a")
    config_path = write_avd(profile, image, tmp_path / "avd")
    pointer = tmp_path / "avd" / "bz3x-parity-vhal.ini"
    assert config_path.is_file()
    assert pointer.is_file()
    assert b"\r\n" not in config_path.read_bytes()
    text = config_path.read_text(encoding="utf-8")
    assert "hw.cpu.arch=arm64\n" in text
    assert "PlayStore.enabled=false\n" in text
    assert "target=android-34\n" in pointer.read_text(encoding="utf-8")


def test_vehicle_displays_replace_synthetic(profile: VehicleProfile) -> None:
    twin = load_twin_profile("parity-user")
    assert twin.uses_synthetic_displays
    real = twin.with_vehicle_displays(profile)
    assert not real.uses_synthetic_displays
    assert [(d.role.value, d.width_px, d.height_px) for d in real.displays] == [
        ("center", 2560, 1440),
        ("cluster", 1920, 720),
    ]


def test_emulator_argv(tmp_path: Path) -> None:
    profile = load_twin_profile("parity-user")
    argv = emulator_argv(
        tmp_path, profile, headless=True, gpu="swiftshader_indirect", wipe_data=True
    )
    assert argv[1:3] == ["-avd", "bz3x-parity-user"]
    assert "-no-window" in argv
    assert "-wipe-data" in argv
    assert argv[argv.index("-port") + 1] == "5554"
    assert argv[argv.index("-gpu") + 1] == "swiftshader_indirect"
    assert "-writable-system" not in argv
    with pytest.raises(ValueError, match="GPU"):
        emulator_argv(tmp_path, profile, headless=False, gpu="vulkan-magic")


def test_twin_environment_uses_own_adb_port(tmp_path: Path) -> None:
    env = twin_environment(tmp_path / "sdk", tmp_path / "avd", 5038)
    assert env["ANDROID_ADB_SERVER_PORT"] == "5038"
    assert env["ANDROID_SDK_ROOT"] == str(tmp_path / "sdk")
    assert env["ANDROID_AVD_HOME"] == str(tmp_path / "avd")


def test_host_memory_is_known() -> None:
    from bz3x_studio.twin.host import total_memory_bytes

    memory = total_memory_bytes()
    assert memory is not None
    assert memory > 1024**3
