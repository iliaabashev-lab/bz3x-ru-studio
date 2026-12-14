"""Драйверы Windows из папки переноса: что стоит, установка через pnputil, скачивание."""

from __future__ import annotations

import argparse
import ctypes
import hashlib
import io
import sys
import zipfile
from collections.abc import Sequence
from pathlib import Path

import pytest

from bz3x_studio import cli_autopilot, cli_drivers
from bz3x_studio.bundle import Bundle
from bz3x_studio.car import windows_drivers as drivers


def lay_out(root: Path, *, android: bool = True) -> None:
    for package in drivers.PACKAGES:
        if package.key == "android" and not android:
            continue
        folder = package.path(root)
        folder.mkdir(parents=True, exist_ok=True)
        for inf in package.infs:
            (folder / inf).write_text("[Version]\n", encoding="ascii")


def test_staged_by_driver_store_folder_names(tmp_path: Path) -> None:
    lay_out(tmp_path, android=False)
    listing = frozenset({"ftdibus.inf_amd64_0123abcd", "ftdiport.inf_amd64_4567"})
    states = {state.package.key: state for state in drivers.check(tmp_path, listing)}
    assert states["ftdi"].staged
    assert not states["ch341"].staged
    assert states["ch341"].needs_install, "лежит в папке, в Windows нет"
    assert states["android"].missing_files == ("android_winusb.inf",)
    assert not states["android"].needs_install, "без файлов ставить нечего"
    only_bus = frozenset({"ftdibus.inf_amd64_0123abcd"})
    ftdi = next(s for s in drivers.check(tmp_path, only_bus) if s.package.key == "ftdi")
    assert not ftdi.staged, "без ftdiport.inf нет COM-порта: пакет считается неустановленным"
    assert not drivers.is_staged("ch341ser.inf", frozenset({"ch341ser.inf.bak"}))
    lines = drivers.status_lines(drivers.check(tmp_path, listing), tmp_path)
    assert lines[0].startswith("  ДА   адаптер ELS27")
    assert "в Windows не установлен" in lines[1]
    assert "нет android_winusb.inf" in lines[2]


def test_install_calls_pnputil_for_each_missing_inf(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    lay_out(tmp_path)
    monkeypatch.setattr(drivers, "store_listing", lambda store=None: frozenset({"ch341ser.inf_x"}))
    calls: list[list[str]] = []

    def runner(argv: Sequence[str], timeout_s: float) -> tuple[int, str]:
        calls.append(list(argv))
        return (5, "Отказано в доступе.\n") if "android_winusb.inf" in argv[2] else (259, "")

    lines = drivers.install(tmp_path, runner)
    infs = [Path(call[2]).name for call in calls]
    assert infs == ["ftdibus.inf", "ftdiport.inf", "android_winusb.inf"], "CH341 уже стоит"
    assert all(call[1] == "/add-driver" and call[3] == "/install" for call in calls)
    assert lines[0].endswith("ftdibus.inf: готово"), "код 259: устройства нет, пакет добавлен"
    assert "ошибка, код 5" in lines[2]
    assert "Отказано в доступе." in lines[3]


def test_google_prompt_waits_longer_and_explains_timeout(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    lay_out(tmp_path)
    monkeypatch.setattr(
        drivers,
        "store_listing",
        lambda store=None: frozenset({"ftdibus.inf_x", "ftdiport.inf_x", "ch341ser.inf_x"}),
    )
    timeouts: list[float] = []
    told: list[str] = []

    def runner(argv: Sequence[str], timeout_s: float) -> tuple[int, str]:
        timeouts.append(timeout_s)
        return -1, f"pnputil не ответил за {timeout_s:.0f} с"

    lines = drivers.install(tmp_path, runner, notify=told.append)
    assert timeouts == [drivers.PROMPT_TIMEOUT_S], "окно Google ждёт оператора дольше"
    assert len(told) == 1
    assert "Google LLC" in told[0]
    assert "«Установить»" in told[0]
    assert "ошибка, код -1" in lines[0]
    assert "запустите ДРАЙВЕРЫ.cmd ещё раз" in lines[-1]


def test_pending_only_on_windows(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    lay_out(tmp_path)
    monkeypatch.setattr(drivers, "store_listing", lambda store=None: frozenset())
    monkeypatch.setattr(sys, "platform", "linux")
    assert drivers.pending(tmp_path) == []
    monkeypatch.setattr(sys, "platform", "win32")
    assert [s.package.key for s in drivers.pending(tmp_path)] == ["ftdi", "ch341", "android"]
    monkeypatch.setattr(drivers, "store_listing", lambda store=None: None)
    assert drivers.pending(tmp_path) == [], "хранилище не читается: не мешать визиту"


def _zip(files: dict[str, bytes]) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        for name, data in files.items():
            archive.writestr(name, data)
    return buffer.getvalue()


def test_fetch_checks_sha_and_keeps_ready_folders(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cab = b"cab-bytes"
    archive = _zip({"usb_driver/android_winusb.inf": b"inf", "usb_driver/amd64/x.dll": b"dll"})
    packages = (
        drivers.DriverPackage(
            "ftdi",
            "FTDI",
            ("drivers", "ftdi"),
            ("ftdibus.inf",),
            "https://x/cab",
            hashlib.sha256(cab).hexdigest(),
        ),
        drivers.DriverPackage(
            "android",
            "Google",
            ("runtime", "usb"),
            ("android_winusb.inf",),
            "https://x/zip",
            hashlib.sha256(archive).hexdigest(),
            "usb_driver/",
        ),
    )
    monkeypatch.setattr(drivers, "PACKAGES", packages)
    payload = {"https://x/cab": cab, "https://x/zip": archive}

    def download(url: str, target: Path) -> None:
        target.write_bytes(payload[url])

    def expand(_cab: Path, target: Path) -> None:
        (target / "ftdibus.inf").write_text("inf", encoding="ascii")

    lines = drivers.fetch(tmp_path, download=download, expand=expand)
    assert (tmp_path / "drivers" / "ftdi" / "ftdibus.inf").is_file()
    assert (tmp_path / "runtime" / "usb" / "amd64" / "x.dll").read_bytes() == b"dll"
    assert len(lines) == 2
    again = drivers.fetch(tmp_path, download=download, expand=expand)
    assert all("уже в" in line for line in again), "готовые папки не перезаписываются"

    payload["https://x/cab"] = b"tampered"
    (tmp_path / "drivers" / "ftdi" / "ftdibus.inf").unlink()
    with pytest.raises(ValueError, match="SHA-256"):
        drivers.fetch(tmp_path, download=download, expand=expand)


def test_zip_member_outside_folder_is_refused(tmp_path: Path) -> None:
    archive = tmp_path / "a.zip"
    archive.write_bytes(_zip({"usb_driver/../../evil.inf": b"x"}))
    with pytest.raises(ValueError, match="вне папки"):
        drivers._unzip(archive, tmp_path / "out", "usb_driver/")


def test_shell_execute_info_layout() -> None:
    expected = 112 if ctypes.sizeof(ctypes.c_void_p) == 8 else 60
    assert ctypes.sizeof(drivers._ShellExecuteInfo) == expected, "SHELLEXECUTEINFOW из Windows SDK"


def bundle_at(root: Path) -> Bundle:
    return Bundle(root, "windows-x86_64")


def test_ensure_installed_elevates_and_reports_cancel(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    lay_out(tmp_path)
    state = {"left": True}
    monkeypatch.setattr(sys, "platform", "win32")
    monkeypatch.setattr(drivers, "is_admin", lambda: False)
    monkeypatch.setattr(
        drivers,
        "store_listing",
        lambda store=None: (
            frozenset()
            if state["left"]
            else frozenset(
                {"ftdibus.inf_a", "ftdiport.inf_a", "ch341ser.inf_a", "android_winusb.inf_a"}
            )
        ),
    )
    monkeypatch.setattr(drivers, "run_elevated", lambda argv, cwd, timeout_s: None)
    assert not cli_drivers.ensure_installed(bundle_at(tmp_path))
    assert "нужно нажать «Да»" in capsys.readouterr().out

    seen: list[list[str]] = []

    def elevated(argv: Sequence[str], cwd: Path, timeout_s: float) -> int:
        seen.append(list(argv))
        log = Path(argv[argv.index("--log") + 1])
        log.write_text("адаптер ELS27 (чип FTDI), ftdibus.inf: готово\n", encoding="utf-8")
        state["left"] = False
        return 0

    monkeypatch.setattr(drivers, "run_elevated", elevated)
    assert cli_drivers.ensure_installed(bundle_at(tmp_path))
    out = capsys.readouterr().out
    assert "Нажмите «Да»" in out
    assert "ftdibus.inf: готово" in out, "журнал процесса с правами администратора показан"
    assert "  ДА   адаптер ELS27" in out
    assert seen[0][-4:] == ["install", "--elevated", "--log", seen[0][-1]]


def test_autopilot_installs_missing_drivers_or_warns(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    lay_out(tmp_path)
    monkeypatch.setenv("BZ3X_BUNDLE", str(tmp_path))
    todo = drivers.check(tmp_path, frozenset())
    monkeypatch.setattr(cli_autopilot, "DRIVERS_PENDING", lambda root: todo)
    called: list[Path] = []

    def install(bundle: Bundle) -> bool:
        called.append(bundle.root)
        return True

    monkeypatch.setattr(cli_autopilot, "DRIVERS_INSTALL", install)
    args = argparse.Namespace(non_interactive=True)
    cli_autopilot.drivers_before_car(args)
    assert called == []
    assert "запустите ДРАЙВЕРЫ.cmd" in capsys.readouterr().out
    monkeypatch.setattr(cli_autopilot, "STDIN_TTY", lambda: True)
    cli_autopilot.drivers_before_car(argparse.Namespace(non_interactive=False))
    assert called == [tmp_path.resolve()]
    assert "ставлю их из папки переноса" in capsys.readouterr().out


def test_cli_drivers_outside_windows(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(sys, "platform", "darwin")
    args = argparse.Namespace(action="install", dest=None, elevated=False, log=None)
    assert cli_drivers.cmd_drivers(args) == 0
    assert "встроены в систему" in capsys.readouterr().out


def test_run_elevated_is_windows_only(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    monkeypatch.setattr(sys, "platform", "linux")
    assert drivers.run_elevated(["cmd"], tmp_path, 1) is None


def test_arm_laptop_is_stopped_at_home(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    """Ноутбук на ARM: ДРАЙВЕРЫ говорят об этом дома, автопилот не пытается ставить amd64."""
    monkeypatch.setattr(sys, "platform", "win32")
    monkeypatch.setattr(drivers, "NATIVE_MACHINE", lambda: drivers.IMAGE_FILE_MACHINE_ARM64)
    assert drivers.windows_on_arm()
    args = argparse.Namespace(action="install", dest=None, elevated=False, log=None)
    assert cli_drivers.cmd_drivers(args) == 1
    assert "Intel или AMD" in capsys.readouterr().out
    called: list[Path] = []
    monkeypatch.setattr(cli_autopilot, "DRIVERS_INSTALL", lambda bundle: called.append(bundle.root))
    cli_autopilot.drivers_before_car(argparse.Namespace(non_interactive=False))
    assert called == []
    assert "ВНИМАНИЕ: Ноутбук на процессоре ARM" in capsys.readouterr().out
    monkeypatch.setattr(drivers, "NATIVE_MACHINE", lambda: 0x8664)
    assert not drivers.windows_on_arm()


def test_native_machine_on_this_windows() -> None:
    if sys.platform != "win32":
        pytest.skip("только Windows")
    assert drivers.NATIVE_MACHINE() in {0x8664, drivers.IMAGE_FILE_MACHINE_ARM64}
