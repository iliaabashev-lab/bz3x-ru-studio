"""Действия журнала на поддельной машине: установка, разрешения, appops, запуск, откат."""

from __future__ import annotations

import json
import subprocess
from collections.abc import Sequence
from pathlib import Path

import pytest

from bz3x_studio.car.device import AdbCar, DebugLog, mask_vins
from bz3x_studio.contracts.common import sha256_hex
from bz3x_studio.contracts.rollback_manifest import (
    Action,
    AppConfigure,
    AppForceStop,
    AppLaunch,
    AppOpSet,
    DeviceIdleWhitelist,
    InstallPackage,
    NotificationListenerSet,
    PackageSetEnabled,
    PermissionGrant,
    PermissionRevoke,
    UninstallPackage,
)
from bz3x_studio.orchestrator.actions import (
    ActionContext,
    ActionError,
    CorruptTransfer,
    DeviceLost,
    PermissionDenied,
    apply_action,
    classify,
    config_marker,
    read_config_marker,
    verify_action,
)
from bz3x_studio.twin.runner import AdbRunner, CommandResult
from tests.conftest import VIN_A, fake_helper_dex
from tests.fake_car import FakeCar, fake_apk

APP = "ru.bz3x.assistant"
DRIVER = 10
MIC = "android.permission.RECORD_AUDIO"


def repo(tmp_path: Path, *files: bytes) -> tuple[dict[str, Path], tuple[str, ...]]:
    assets: dict[str, Path] = {}
    for index, data in enumerate(files):
        path = tmp_path / f"part{index}.apk"
        path.write_bytes(data)
        assets[sha256_hex(data)] = path
    return assets, tuple(assets)


def context(car: FakeCar, assets: dict[str, Path]) -> ActionContext:
    return ActionContext(car, assets=lambda sha: assets[sha], helper_dex=fake_helper_dex())


def install_action(shas: tuple[str, ...], version: int = 3) -> InstallPackage:
    return InstallPackage(package=APP, user_id=DRIVER, version_code=version, apk_sha256=shas)


def _helper_installs(car: FakeCar) -> list[tuple[str, ...]]:
    return [cmd for cmd in car.log if cmd and cmd[0] == "env" and "install" in cmd]


def test_split_install_for_driver_only(tmp_path: Path) -> None:
    car = FakeCar.android11()
    base = fake_apk(APP, 3, permissions=[MIC])
    split = fake_apk(APP, 3, split="config.arm64_v8a")
    assets, shas = repo(tmp_path, base, split)
    ctx = context(car, assets)
    action = install_action(shas)
    apply_action(ctx, action)
    assert verify_action(ctx, action) is None
    assert car.packages[APP][DRIVER].installed
    assert not car.packages[APP][0].installed, "у системного пользователя не ставится"
    run = _helper_installs(car)[0]
    assert run[1] == "CLASSPATH=/data/local/tmp/bz3x/helper.dex"
    assert run[2:5] == ("app_process64", "/system/bin", "ru.bz3x.installer.Main")
    assert tuple(run[run.index("--user") : run.index("--user") + 2]) == ("--user", "10")
    assert not [p for p in car.files if p.startswith("/data/local/tmp/bz3x/")], "файлы убраны"
    assert car.settings.get(("global", None, "hidden_api_policy")) is None, "флаг возвращён"
    apply_action(ctx, action)
    assert len(_helper_installs(car)) == 1, "повтор не ставит"


def test_corrupted_transfer_stops_before_install(tmp_path: Path) -> None:
    car = FakeCar.android11()
    assets, shas = repo(tmp_path, fake_apk(APP, 3))
    car.corrupt_push.add("part0.apk")
    with pytest.raises(CorruptTransfer, match="кабель"):
        apply_action(context(car, assets), install_action(shas))
    assert APP not in car.packages
    assert _helper_installs(car) == []
    assert car.files == {}
    assert car.settings.get(("global", None, "hidden_api_policy")) is None


def test_broken_apk_gives_clear_error_and_cleans_up(tmp_path: Path) -> None:
    car = FakeCar.android11()
    # «APK», который не разберётся: помощник вернёт FAILURE, установка не пройдёт.
    assets, shas = repo(tmp_path, b"PK\x03\x04 not a real apk")
    with pytest.raises(ActionError, match="установка"):
        apply_action(context(car, assets), install_action(shas))
    assert APP not in car.packages
    assert car.files == {}, "временные файлы /data/local/tmp убраны"
    assert car.settings.get(("global", None, "hidden_api_policy")) is None, "флаг возвращён"


def test_install_disabled_gives_operator_message_and_restores(tmp_path: Path) -> None:
    car = FakeCar.android11(install_disabled=True)
    car.settings[("global", None, "hidden_api_policy")] = "0"  # было задано — вернуть ровно его
    assets, shas = repo(tmp_path, fake_apk(APP, 3))
    with pytest.raises(ActionError, match="не разрешает установку"):
        apply_action(context(car, assets), install_action(shas))
    assert APP not in car.packages
    assert car.files == {}
    assert car.settings.get(("global", None, "hidden_api_policy")) == "0", "прежнее значение флага"


def test_install_without_helper_dex_is_clear_error(tmp_path: Path) -> None:
    car = FakeCar.android11()
    assets, shas = repo(tmp_path, fake_apk(APP, 3))
    ctx = ActionContext(car, assets=lambda sha: assets[sha])  # helper_dex=None
    with pytest.raises(ActionError, match=r"helper\.dex"):
        apply_action(ctx, install_action(shas))
    assert car.files == {}


def test_push_timeout_is_lost_link(tmp_path: Path) -> None:
    car = FakeCar.android11(timeout={"push"})
    assets, shas = repo(tmp_path, fake_apk(APP, 3))
    with pytest.raises(DeviceLost):
        apply_action(context(car, assets), install_action(shas))


@pytest.mark.parametrize(
    "message",
    [
        "error: device offline",
        "adb: device offline",
        "adb: device 'R3CN30ABCDE' not found",
        "adb: no devices/emulators found",
        "error: closed",
        # Настоящий adb.exe 37 на Windows без устройства (сняты 15.12.2026):
        "getprop sys.boot_completed: код 1: adb.exe: device 'NOPE' not found",
        "pm list users: код 1: adb.exe: no devices/emulators found",
        "reboot: код 1: error: device 'NOPE' not found",
        "pull /x: код 1: adb: error: failed to get feature set: device 'NOPE' not found",
        "push a.apk /x: код 1: adb.exe: device offline",
    ],
)
def test_lost_link_in_old_and_new_adb_wording(message: str) -> None:
    # platform-tools 3x пишут «adb: device offline»: это обрыв (пауза), а не сбой шага.
    assert isinstance(classify(message), DeviceLost)


@pytest.mark.parametrize(
    "message",
    [
        "cmd overlay enable x: код 1: Error: Unable to find overlay x",
        "pm grant ru.x android.permission.Y: код 255: Exception occurred while executing",
        "settings get global x: код 1: cmd: Can't find service: settings",
    ],
)
def test_command_failures_are_not_lost_link(message: str) -> None:
    assert not isinstance(classify(message), DeviceLost)


def test_other_installed_version_is_refused(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.add_package(APP, 0, DRIVER, version_code=9)
    assets, shas = repo(tmp_path, fake_apk(APP, 3))
    with pytest.raises(ActionError, match="версии 9"):
        apply_action(context(car, assets), install_action(shas))


def test_same_version_for_other_user_uses_install_existing(tmp_path: Path) -> None:
    car = FakeCar.android11()
    data = fake_apk(APP, 3)
    car.add_package(APP, 0, apks=[data], version_code=3)
    car.packages[APP].users[DRIVER] = type(car.packages[APP][0])(installed=False)
    assets, shas = repo(tmp_path, data)
    apply_action(context(car, assets), install_action(shas))
    assert car.packages[APP][DRIVER].installed
    assert ("pm", "install-existing", "--user", "10", APP) in car.log


def test_grants_appops_deviceidle_listener_launch_and_undo(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.add_package(APP, 0, DRIVER, permissions=[MIC])
    ctx = ActionContext(car)
    component = f"{APP}/.cluster.NavListener"
    forward: list[Action] = [
        PermissionGrant(package=APP, permission=MIC, user_id=DRIVER),
        AppOpSet(package=APP, op="SYSTEM_ALERT_WINDOW", mode="allow", user_id=DRIVER),
        AppOpSet(package=APP, op="RUN_IN_BACKGROUND", mode="allow", user_id=DRIVER),
        DeviceIdleWhitelist(package=APP, present=True),
        NotificationListenerSet(component=component, user_id=DRIVER, allowed=True),
        AppLaunch(component=f"{APP}/.MainActivity", user_id=DRIVER, display_id=0),
    ]
    backward: list[Action] = [
        PermissionRevoke(package=APP, permission=MIC, user_id=DRIVER),
        AppOpSet(package=APP, op="SYSTEM_ALERT_WINDOW", mode="default", user_id=DRIVER),
        AppOpSet(package=APP, op="RUN_IN_BACKGROUND", mode="default", user_id=DRIVER),
        DeviceIdleWhitelist(package=APP, present=False),
        NotificationListenerSet(component=component, user_id=DRIVER, allowed=False),
        AppForceStop(package=APP, user_id=DRIVER),
    ]
    for action in forward:
        apply_action(ctx, action)
        assert verify_action(ctx, action) is None, action.kind
    assert ("appops", "set", "--user", "10", APP, "SYSTEM_ALERT_WINDOW", "allow") in car.log
    assert car.settings[("secure", DRIVER, "enabled_notification_listeners")] == (
        f"{APP}/{APP}.cluster.NavListener"
    )
    for action in backward:
        apply_action(ctx, action)
        assert verify_action(ctx, action) is None, action.kind
    assert "user" not in car.deviceidle.get(APP, set())


def test_permission_refusal_is_classified(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.add_package(APP, 0, DRIVER, permissions=[MIC])
    car.fail["pm grant"] = (
        "Exception occurred while executing 'grant':\n"
        "java.lang.SecurityException: grantRuntimePermission: Neither user 2000 nor current "
        "process has android.permission.GRANT_RUNTIME_PERMISSIONS."
    )
    with pytest.raises(PermissionDenied):
        apply_action(ActionContext(car), PermissionGrant(package=APP, permission=MIC, user_id=10))


def test_disable_user_and_uninstall(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.add_package("com.example.music", 0, DRIVER, system=True)
    ctx = ActionContext(car)
    disable = PackageSetEnabled(package="com.example.music", user_id=DRIVER, state="disabled_user")
    apply_action(ctx, disable)
    assert verify_action(ctx, disable) is None
    car.add_package(APP, 0, DRIVER)
    uninstall = UninstallPackage(package=APP, user_id=DRIVER)
    apply_action(ctx, uninstall)
    assert verify_action(ctx, uninstall) is None
    apply_action(ctx, uninstall)
    assert sum(1 for cmd in car.log if cmd[:2] == ("pm", "uninstall")) == 1


# --- канал adb ------------------------------------------------------------------------


class Executor:
    def __init__(self, *, hang: bool = False) -> None:
        self.calls: list[list[str]] = []
        self.hang = hang

    def __call__(self, argv: Sequence[str], timeout: float) -> CommandResult:
        self.calls.append(list(argv))
        if self.hang:
            raise subprocess.TimeoutExpired(list(argv), timeout)
        return CommandResult(tuple(argv), 0, f"VIN {VIN_A}\n", "")


def test_adb_car_logs_commands_with_masked_vin(tmp_path: Path) -> None:
    executor = Executor()
    runner = AdbRunner(Path("adb"), server_port=5039, serial="CAR", executor=executor)
    log = DebugLog(tmp_path / "debug.jsonl")
    car = AdbCar(runner, log=log)
    result = car(["getprop", "ro.serialno"])
    assert result.argv == ("getprop", "ro.serialno")
    car.push(tmp_path / "a.apk", "/data/local/tmp/bz3x/a.apk", 60)
    log.close()
    assert executor.calls[0][-2:] == ["shell", "getprop ro.serialno"]
    assert executor.calls[1][-3:] == ["push", str(tmp_path / "a.apk"), "/data/local/tmp/bz3x/a.apk"]
    text = (tmp_path / "debug.jsonl").read_text(encoding="utf-8")
    assert VIN_A not in text
    assert json.loads(text.splitlines()[0])["code"] == 0


def test_adb_car_timeout_is_logged_and_raised(tmp_path: Path) -> None:
    runner = AdbRunner(Path("adb"), server_port=5039, serial="CAR", executor=Executor(hang=True))
    log = DebugLog(tmp_path / "debug.jsonl")
    with pytest.raises(subprocess.TimeoutExpired):
        AdbCar(runner, log=log).run_long(["pm", "install-commit", "1"], 600)
    log.close()
    assert '"timeout"' in (tmp_path / "debug.jsonl").read_text(encoding="utf-8")


def test_vin_masking_keeps_hashes() -> None:
    digest = "a" * 64
    assert mask_vins(f"{VIN_A} {digest} 12345678901234567") == (
        f"LZZ{'*' * 10}{VIN_A[-4:]} {digest} 12345678901234567"
    )


# --- ключ облака ассистента ---------------------------------------------------------------

SECRET = "toy-test-token-fedcba9876543210"


def configure(secret_sha256: str) -> AppConfigure:
    return AppConfigure(
        component=f"{APP}/.MainActivity",
        user_id=10,
        secret="toy_token",
        secret_sha256=secret_sha256,
    )


def test_configure_error_and_debug_log_hide_token(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.fail["am start"] = "Error: Activity not started, unable to resolve Intent"
    ctx = ActionContext(car, secrets={"toy_token": SECRET}.get)
    with pytest.raises(ActionError) as caught:
        apply_action(ctx, configure(sha256_hex(SECRET.encode())))
    assert SECRET not in str(caught.value)
    assert "***" in str(caught.value)
    log = DebugLog(tmp_path / "debug.jsonl")
    log.write("adb", command=f"am start -n {APP}/.MainActivity --es token {SECRET}")
    log.close()
    assert SECRET not in (tmp_path / "debug.jsonl").read_text(encoding="utf-8")


def test_configure_without_secret_in_bundle_is_refused() -> None:
    car = FakeCar.android11()
    with pytest.raises(CorruptTransfer):
        apply_action(ActionContext(car), configure("0" * 64))
    assert not any(command[0] == "am" for command in car.log), "без ключа машина не трогается"


def test_configure_verify_reads_marker() -> None:
    car = FakeCar.android11(app_data_locked=False)
    action = configure(sha256_hex(SECRET.encode()))
    missing = verify_action(ActionContext(car), action)
    assert missing is not None, "нет подтверждения ключа: расхождение, а не тихий успех"
    assert "не подтвердило" in missing
    car.files[config_marker(APP, 10)] = b"%s\n" % (b"1" * 64)
    assert verify_action(ActionContext(car), action) is not None
    car.files[config_marker(APP, 10)] = (sha256_hex(SECRET.encode()) + "\n").encode()
    assert verify_action(ActionContext(car), action) is None


def test_configure_confirmed_by_app_when_folder_locked() -> None:
    """Android 11: папку водителя shell не читает, ключ подтверждает сам Той (am broadcast)."""
    car = FakeCar.android11()
    car.add_package(APP, 10)
    ctx = ActionContext(car, secrets={"toy_token": SECRET}.get)
    action = configure(sha256_hex(SECRET.encode()))
    car.files[config_marker(APP, 10)] = b"%s\n" % (b"1" * 64)
    assert read_config_marker(car, APP, 10) is None, "ключа у приложения нет, файл не читается"
    apply_action(ctx, action)
    assert read_config_marker(car, APP, 10) == sha256_hex(SECRET.encode())
    assert verify_action(ctx, action) is None
    car.packages[APP][10].token_sha = "1" * 64
    assert verify_action(ctx, action) is not None
    assert read_config_marker(car, "com.other.app", 10) is None, "нет приёмника: не ошибка"
