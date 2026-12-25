"""Раздел 2 ТЗ: валидатор команд, новые действия журнала, ConfigReceiver, остановка приложения."""

from __future__ import annotations

import hashlib
from pathlib import Path

import pytest

from bz3x_studio.contracts.common import sha256_hex
from bz3x_studio.contracts.rollback_manifest import (
    AppConfigure,
    AppForceStop,
    FilePush,
    FileRemove,
    LocaleSet,
    OverlayFabricate,
    OverlayRemove,
    OverlaySetEnabled,
    RestorePackage,
    TimeZoneSet,
)
from bz3x_studio.orchestrator.actions import (
    TMP_DIR,
    ActionContext,
    ActionError,
    ForbiddenCommand,
    UnsupportedAction,
    apply_action,
    run_checked,
    validate_command,
    verify_action,
)
from tests.fake_car import FakeCar

APP = "ru.bz3x.assistant"
DRIVER = 10
OVERLAY = "com.android.systemui.auto_generated_rro_vendor__"


# --- валидатор команд ---------------------------------------------------------------------


@pytest.mark.parametrize(
    "args",
    [
        ("dd", "if=/dev/zero", "of=/sdcard/x"),
        ("mount", "-o", "remount,rw", "/system"),
        ("setprop", "persist.sys.locale", "ru-RU"),
        ("reboot", "recovery"),
        ("su", "-c", "id"),
        ("sm", "format", "public:179,1"),
        ("cmd", "recovery", "wipe"),
        ("cat", "/dev/block/by-name/boot"),
        ("rm", "-rf", "/system/app"),
        ("rm", "-r", "/data/local/tmp"),
        ("rm", "-rf", "/data/local/tmp/../../data"),
        ("rm", "-rf", "/sdcard/bz3x/.."),
        ("rm", "-fr", "/sdcard"),
        ("mkfs.ext4", "/dev/block/sda1"),
        ("update_engine_client", "--update", "--payload=file:///data/ota_package/payload.bin"),
        ("bootctl", "set-active-boot-slot", "1"),
        ("snapshotctl", "merge"),
    ],
)
def test_forbidden_commands(args: tuple[str, ...]) -> None:
    with pytest.raises(ForbiddenCommand):
        validate_command(args)


@pytest.mark.parametrize(
    "args",
    [
        ("rm", "-rf", f"{TMP_DIR}"),
        ("rm", "-rf", "/data/local/tmp/bz3x/sub"),
        ("rm", "-r", "/sdcard/Download/bz3x"),
        ("rm", "-f", "/data/local/tmp/bz3x/a.apk"),
        ("settings", "put", "global", "auto_time_zone", "0"),
        ("cmd", "overlay", "enable", "--user", "10", OVERLAY),
    ],
)
def test_allowed_commands(args: tuple[str, ...]) -> None:
    validate_command(args)


def test_forbidden_command_never_reaches_car() -> None:
    car = FakeCar.android11()
    with pytest.raises(ForbiddenCommand):
        run_checked(car, "setprop", "ro.debuggable", "1")
    assert not car.log


# --- новые действия -----------------------------------------------------------------------


def ctx(car: FakeCar, assets: dict[str, Path] | None = None, *, sdk: int = 30) -> ActionContext:
    found = assets or {}
    return ActionContext(car, assets=lambda sha: found[sha], sdk=sdk)


def test_restore_package_returns_app_to_driver() -> None:
    car = FakeCar.android11()
    car.add_package("com.example.music", 0, DRIVER, version_code=7)
    car.packages["com.example.music"].users[DRIVER] = type(car.packages["com.example.music"][0])(
        installed=False
    )
    action = RestorePackage(
        package="com.example.music",
        user_id=DRIVER,
        version_code=7,
        apk_sha256=("a" * 64,),
        archive_entry="apks/com.example.music/base.apk",
    )
    apply_action(ctx(car), action)
    assert ("pm", "install-existing", "--user", "10", "com.example.music") in car.log
    assert verify_action(ctx(car), action) is None
    newer = action.model_copy(update={"version_code": 5})
    with pytest.raises(ActionError, match="заводской архив"):
        apply_action(ctx(car), newer)


@pytest.mark.parametrize("dump_state", [True, False])
def test_overlay_enable_disable_and_remove(dump_state: bool) -> None:
    car = FakeCar.android11(overlay_dump_state=dump_state)
    off = OverlaySetEnabled(overlay_name=OVERLAY, enabled=False, user_id=DRIVER)
    apply_action(ctx(car), off)
    assert car.overlays[OVERLAY] is False
    assert verify_action(ctx(car), off) is None
    on = off.model_copy(update={"enabled": True})
    apply_action(ctx(car), on)
    assert verify_action(ctx(car), on) is None
    remove = OverlayRemove(overlay_name=OVERLAY, user_id=DRIVER)
    apply_action(ctx(car), remove)
    assert car.overlays[OVERLAY] is False, "удаления из shell нет: наложение выключается"
    assert verify_action(ctx(car), remove) is None


@pytest.mark.parametrize("sdk", [30, 31, 34])
def test_overlay_fabricate_is_unsupported(sdk: int) -> None:
    car = FakeCar.android11()
    action = OverlayFabricate(
        overlay_name="ru.bz3x.overlay:labels",
        target_package="com.android.systemui",
        user_id=DRIVER,
        resources_sha256="b" * 64,
    )
    with pytest.raises(UnsupportedAction):
        apply_action(ctx(car, sdk=sdk), action)
    assert not car.writes()


def test_locale_and_timezone() -> None:
    car = FakeCar.android11()
    locale = LocaleSet(locales=("ru-RU", "en-US"), user_id=DRIVER)
    apply_action(ctx(car), locale)
    assert car.locale(DRIVER) == "ru-RU,en-US"
    assert verify_action(ctx(car), locale) is None
    zone = TimeZoneSet(zone="Europe/Moscow")
    apply_action(ctx(car), zone)
    assert car.props["persist.sys.timezone"] == "Europe/Moscow"
    assert verify_action(ctx(car), zone) is None


def test_file_push_is_atomic_and_cleaned(tmp_path: Path) -> None:
    car = FakeCar.android11()
    data = b"bz3x" * 1000
    local = tmp_path / "data.bin"
    local.write_bytes(data)
    sha = sha256_hex(data)
    remote = "/sdcard/Android/media/ru.bz3x.assistant/voice.bin"
    push = FilePush(remote_path=remote, sha256=sha, size_bytes=len(data))
    apply_action(ctx(car, {sha: local}), push)
    assert car.files[remote] == data
    assert verify_action(ctx(car), push) is None
    assert not [path for path in car.files if path.startswith(TMP_DIR)], "временный файл убран"
    assert not [path for path in car.files if path.endswith(".bz3x-part")]
    stranger = FileRemove(remote_path=remote, expected_sha256="c" * 64)
    with pytest.raises(ActionError):
        apply_action(ctx(car), stranger)
    assert remote in car.files, "чужой файл не удаляется"
    remove = FileRemove(remote_path=remote, expected_sha256=sha)
    apply_action(ctx(car), remove)
    assert remote not in car.files
    assert verify_action(ctx(car), remove) is None


def test_file_push_refuses_wrong_size(tmp_path: Path) -> None:
    car = FakeCar.android11()
    local = tmp_path / "x.bin"
    local.write_bytes(b"12345")
    sha = sha256_hex(b"12345")
    with pytest.raises(ActionError):
        apply_action(
            ctx(car, {sha: local}),
            FilePush(remote_path="/sdcard/x.bin", sha256=sha, size_bytes=9),
        )


# --- ключ облака через ConfigReceiver ---------------------------------------------------


def _configure(car: FakeCar, token: str) -> AppConfigure:
    car.add_package(APP, DRIVER, version_code=9)
    return AppConfigure(
        component=f"{APP}/.MainActivity",
        user_id=DRIVER,
        secret="toy_token",
        secret_sha256=hashlib.sha256(token.encode()).hexdigest(),
    )


@pytest.mark.parametrize("receiver", [True, False])
def test_configure_by_receiver_or_fallback(receiver: bool) -> None:
    token = "t0k3n-secret-value"
    car = FakeCar.android11(config_receiver=receiver)
    action = _configure(car, token)
    context = ActionContext(car, secrets={"toy_token": token}.get)
    apply_action(context, action)
    commands = [" ".join(command) for command in car.log]
    assert any(".ConfigReceiver" in command for command in commands)
    started = any(command.startswith("am start") for command in commands)
    assert started is (not receiver), "запасной am start только без приёмника (APK v8)"
    assert verify_action(context, action) is None
    assert all(token not in command for command in commands if "--es" not in command)


def test_force_stop_verified_by_pidof_and_dumpsys() -> None:
    car = FakeCar.android11()
    car.add_package(APP, DRIVER)
    action = AppForceStop(package=APP, user_id=DRIVER)
    assert verify_action(ctx(car), action) is not None, "процесс ещё жив"
    apply_action(ctx(car), action)
    assert verify_action(ctx(car), action) is None
