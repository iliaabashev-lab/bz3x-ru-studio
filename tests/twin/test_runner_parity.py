"""Канал adb, подготовка двойника и проверка Parity на имитации устройства.

FakeDevice отвечает так, как отвечают команды AAOS 14 (форматы сверены с
UserManagerService, ActivityManagerShellCommand, WindowManagerShellCommand).
"""

from __future__ import annotations

import asyncio
import dataclasses
import shlex
from collections.abc import Sequence
from pathlib import Path

import pytest

from bz3x_studio.twin import blackhole
from bz3x_studio.twin.faults import (
    FAULTS,
    FILL_FILE,
    FaultChannel,
    fill_command,
    parse_df_available_kib,
    simulated_voltage_file,
    write_simulated_voltage,
)
from bz3x_studio.twin.parity import (
    evaluate,
    parse_created_user,
    parse_displays,
    parse_int,
    parse_packages,
    parse_user_list,
    parse_wm_density,
    parse_wm_size,
)
from bz3x_studio.twin.profile import load_twin_profile
from bz3x_studio.twin.runner import (
    AdbRunner,
    CommandResult,
    TwinCommandError,
    collect_parity_facts,
    provision,
    remote_command,
)

# `dumpsys display` двойника AAOS 14 из облачного прогона (только строки DisplayInfo).
DUMPSYS_DISPLAY = (
    Path(__file__).resolve().parents[1] / "data" / "aaos14_twin" / "displays.txt"
).read_text(encoding="utf-8")


class FakeDevice:
    """Минимальная модель AAOS user-сборки: пользователи, пакеты, свойства."""

    def __init__(self, build_type: str = "user", *, uninstall_restricted: bool = False) -> None:
        self.calls: list[list[str]] = []
        # AAOS 11: pm uninstall --user у GMS даёт DELETE_FAILED_USER_RESTRICTED.
        self.uninstall_restricted = uninstall_restricted
        self.disabled: dict[int, set[str]] = {}
        self.users: dict[int, str] = {0: "Driver", 10: "Driver"}
        self.current = 10
        self.next_id = 11
        self.packages: dict[int, set[str]] = {
            10: {"com.google.android.gms", "com.android.vending", "com.android.car.media"}
        }
        self.dumpsys_display = DUMPSYS_DISPLAY
        self.props = {
            "ro.build.type": build_type,
            "ro.debuggable": "0",
            "ro.fw.mu.headless_system_user": "true",
        }

    def __call__(self, argv: Sequence[str], timeout: float) -> CommandResult:
        args = list(argv)
        self.calls.append(args)
        assert args[1:3] == ["-P", "5038"]
        command = args[5:]
        if command[0] != "shell":
            return CommandResult(tuple(args), 0, "OK\n", "")
        words = shlex.split(command[1])
        return CommandResult(tuple(args), 0, self.shell(words), "")

    def shell(self, words: list[str]) -> str:
        match words:
            case ["getprop", name]:
                return self.props.get(name, "") + "\n"
            case ["getenforce"]:
                return "Enforcing\n"
            case ["id", "-u"]:
                return "2000\n"
            case ["sh", "-c", script] if "command -v su" in script:
                return ""
            case ["pm", "create-user", name]:
                user_id = self.next_id
                self.next_id += 1
                self.users[user_id] = name
                self.packages[user_id] = set(self.packages[10])
                return f"Success: created user id {user_id}\n"
            case ["am", "switch-user", user_id]:
                self.current = int(user_id)
                return ""
            case ["am", "get-current-user"]:
                return f"{self.current}\n"
            case ["pm", "list", "users"]:
                lines = [
                    f"\tUserInfo{{{uid}:{name}:{'c13' if uid else '801'}}}"
                    + (" running" if uid in (0, self.current) else "")
                    for uid, name in sorted(self.users.items())
                ]
                return "Users:\n" + "\n".join(lines) + "\n"
            case ["pm", "list", "packages", *flags, "--user", user_id]:
                off = self.disabled.get(int(user_id), set()) if "-e" in flags else set()
                listed = sorted(self.packages[int(user_id)] - off)
                return "".join(f"package:{p}\n" for p in listed)
            case ["pm", "uninstall", "-k", "--user", user_id, package]:
                if self.uninstall_restricted:
                    return "Failure [DELETE_FAILED_USER_RESTRICTED]\n"
                self.packages[int(user_id)].discard(package)
                return "Success\n"
            case ["pm", "disable-user", "--user", user_id, package]:
                self.disabled.setdefault(int(user_id), set()).add(package)
                return f"Package {package} new state: disabled-user\n"
            case ["wm", "size"]:
                return "Physical size: 1920x1080\n"
            case ["wm", "density"]:
                return "Physical density: 160\n"
            case ["dumpsys", "display"]:
                return self.dumpsys_display
            case _:
                return ""


def _runner(device: FakeDevice, *, harness: bool) -> AdbRunner:
    return AdbRunner(
        Path("adb"), server_port=5038, serial="emulator-5554", executor=device, harness=harness
    )


def test_parsers_on_recorded_output() -> None:
    users = parse_user_list(
        "Users:\n\tUserInfo{0:Driver:801} running\n\tUserInfo{11:TwinDriver:c13}\n"
    )
    assert [(u.user_id, u.name, u.running) for u in users] == [
        (0, "Driver", True),
        (11, "TwinDriver", False),
    ]
    assert parse_created_user("Success: created user id 12\n") == 12
    with pytest.raises(ValueError, match="create-user"):
        parse_created_user("Error: couldn't create User.\n")
    assert parse_int("\n11\n") == 11
    with pytest.raises(ValueError, match="число"):
        parse_int("Error")
    assert parse_packages("package:a.b\npackage:c.d\nnoise\n") == {"a.b", "c.d"}
    assert parse_wm_size("Physical size: 2560x1440\nOverride size: 1920x1080\n") == (2560, 1440)
    assert parse_wm_density("Physical density: 200\n") == 200
    displays = parse_displays(DUMPSYS_DISPLAY)
    assert [(d.display_id, d.size, d.kind, d.physical) for d in displays] == [
        (0, "1920x1080", "INTERNAL", True),
        (2, "528x792", "INTERNAL", True),
        (3, "528x692", "VIRTUAL", False),
        (4, "1280x480", "VIRTUAL", False),
    ]
    assert {d.density_dpi for d in displays} == {160}
    assert parse_displays("") == ()


def test_remote_command_survives_adb_joining() -> None:
    command = remote_command(["sh", "-c", f"dd if=/dev/zero of={FILL_FILE} bs=1048576 count=10"])
    assert shlex.split(command) == [
        "sh",
        "-c",
        f"dd if=/dev/zero of={FILL_FILE} bs=1048576 count=10",
    ]
    assert remote_command(["settings", "put", "global", "http_proxy", ":0"]) == (
        "settings put global http_proxy :0"
    )


@pytest.mark.parametrize(
    "command", [["root"], ["remount"], ["disable-verity"], ["sideload", "x.zip"]]
)
def test_privileged_adb_commands_are_refused(command: list[str]) -> None:
    device = FakeDevice()
    with pytest.raises(TwinCommandError, match="Production-Parity"):
        _runner(device, harness=True).run(command)
    assert device.calls == []


def test_product_channel_cannot_escalate() -> None:
    device = FakeDevice()
    product = _runner(device, harness=False)
    for head in ("su", "setenforce", "setprop", "mount", "reboot"):
        with pytest.raises(TwinCommandError, match="запрещена"):
            product.shell(head, "0")
    assert device.calls == []
    assert product.shell("getprop", "ro.build.type").strip() == "user"


def test_provision_is_idempotent(tmp_path: Path) -> None:
    device = FakeDevice()
    profile = load_twin_profile("parity-user")
    runner = _runner(device, harness=True)
    state = tmp_path / "state.json"
    driver_id = provision(runner, profile, state)
    assert driver_id == 12  # 11 занят запасным пользователем: водитель не 10 и не 11
    assert device.current == 12
    assert device.users[12] == "TwinDriver"
    assert "com.google.android.gms" not in device.packages[12]
    assert "com.android.car.media" in device.packages[12]
    calls_after_first = len(device.calls)
    assert provision(runner, profile, state) == 12
    assert len(device.calls) == calls_after_first + 1
    assert sorted(device.users) == [0, 10, 11, 12]


def test_parity_passes_after_provision(tmp_path: Path) -> None:
    device = FakeDevice()
    profile = load_twin_profile("parity-user")
    provision(_runner(device, harness=True), profile, tmp_path / "state.json")
    report = evaluate(profile, collect_parity_facts(_runner(device, harness=False)))
    failed = [check for check in report.checks if not check.ok]
    assert failed == []
    assert report.ok


def test_android11_gms_is_disabled_when_uninstall_is_restricted(tmp_path: Path) -> None:
    """AAOS 11 не удаляет GMS у нового пользователя: подготовка их выключает, Parity их не видит."""
    device = FakeDevice(uninstall_restricted=True)
    profile = load_twin_profile("parity-a11")
    driver_id = provision(_runner(device, harness=True), profile, tmp_path / "state.json")
    assert "com.google.android.gms" in device.packages[driver_id]
    assert "com.google.android.gms" in device.disabled[driver_id]
    report = evaluate(profile, collect_parity_facts(_runner(device, harness=False)))
    assert [check.check_id for check in report.checks if not check.ok] == []


def test_parity_fails_on_default_driver() -> None:
    device = FakeDevice()
    profile = load_twin_profile("parity-user")
    report = evaluate(profile, collect_parity_facts(_runner(device, harness=False)))
    failed = {check.check_id for check in report.checks if not check.ok}
    assert failed == {"driver_is_dynamic", "driver_name", "gms_absent_for_driver"}


def test_parity_catches_root_and_wrong_build() -> None:
    device = FakeDevice(build_type="userdebug")
    profile = load_twin_profile("parity-user")
    facts = collect_parity_facts(_runner(device, harness=False))
    rooted = dataclasses.replace(facts, shell_uid=0, su_present=True, selinux="Permissive")
    failed = {check.check_id for check in evaluate(profile, rooted).checks if not check.ok}
    assert {"build_type", "shell_uid", "no_su_binary", "selinux_enforcing"} <= failed


def test_parity_needs_cluster_geometry(tmp_path: Path) -> None:
    """Два экрана есть всегда (образ добавляет приборку 528x792), поэтому сверяется размер."""
    device = FakeDevice()
    device.dumpsys_display = DUMPSYS_DISPLAY.replace("real 1280 x 480", "real 1024 x 600")
    profile = load_twin_profile("parity-user")
    provision(_runner(device, harness=True), profile, tmp_path / "state.json")
    report = evaluate(profile, collect_parity_facts(_runner(device, harness=False)))
    failed = [check for check in report.checks if not check.ok]
    assert [check.check_id for check in failed] == ["cluster_display"]
    assert failed[0].expected == "1280x480"
    assert "1024x600 VIRTUAL" in failed[0].actual


def test_vhal_profile_expects_userdebug(tmp_path: Path) -> None:
    device = FakeDevice(build_type="userdebug")
    device.props["ro.debuggable"] = "1"
    profile = load_twin_profile("parity-vhal")
    provision(_runner(device, harness=True), profile, tmp_path / "state.json")
    assert evaluate(profile, collect_parity_facts(_runner(device, harness=False))).ok


def test_fault_catalog() -> None:
    assert set(FAULTS) == {
        "thermal-severe",
        "thermal-critical",
        "network-dead",
        "wifi-off",
        "crash-systemui",
        "crash-carservice",
        "vehicle-moving",
        "disk-pressure",
        "low-voltage",
        "adb-link-drop",
    }
    moving = FAULTS["vehicle-moving"]
    assert moving.channel is FaultChannel.VHAL
    assert moving.on[0] == ("cmd", "car_service", "inject-vhal-event", "0x11400400", "8")
    assert moving.on[1][-2:] == ("0x11600207", "4.1667")
    assert moving.off[-1][-1] == "4"
    for fault in FAULTS.values():
        for command in (*fault.on, *fault.off):
            assert command[0] not in ("su", "setprop", "setenforce")


def test_disk_fill_helpers() -> None:
    df = (
        "Filesystem     1K-blocks    Used Available Use% Mounted on\n"
        "/dev/block/dm-5 12345678 2345678  9999999  20% /data\n"
    )
    assert parse_df_available_kib(df) == 9999999
    assert fill_command(9999999, 4096)[-1].endswith(f"count={9999999 // 1024 - 4096}")
    with pytest.raises(ValueError, match="меньше"):
        fill_command(1024 * 100, 4096)


def test_simulated_voltage_file(tmp_path: Path) -> None:
    path = write_simulated_voltage(tmp_path, 12.5)
    assert path == simulated_voltage_file(tmp_path)
    assert path.read_text(encoding="utf-8") == "12.50\n"
    write_simulated_voltage(tmp_path, None)
    assert path.read_text(encoding="utf-8") == ""


def test_blackhole_accepts_and_never_answers() -> None:
    async def scenario() -> bytes:
        stop = asyncio.Event()
        server = asyncio.create_task(blackhole.serve("127.0.0.1", 18999, stop))
        await asyncio.sleep(0.2)
        reader, writer = await asyncio.open_connection("127.0.0.1", 18999)
        writer.write(b"GET / HTTP/1.1\r\nHost: ya.ru\r\n\r\n")
        await writer.drain()
        try:
            data = await asyncio.wait_for(reader.read(1), timeout=0.5)
        except TimeoutError:
            data = b"timeout"
        writer.close()
        stop.set()
        await server
        return data

    assert asyncio.run(scenario()) == b"timeout"
