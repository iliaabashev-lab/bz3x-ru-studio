from __future__ import annotations

from pathlib import Path

import pytest

from bz3x_studio import setup_bundle
from bz3x_studio.cli import ENV_TWIN_HOME, build_parser, main
from bz3x_studio.contracts.common import utc_now
from bz3x_studio.identity import mask_vin, vehicle_key_for_vin
from bz3x_studio.offline_repo import (
    AssetKind,
    OfflineManifest,
    make_asset,
    save_manifest,
)
from bz3x_studio.paths import ENV_DATA_ROOT, DataLayout
from bz3x_studio.registry import VehicleRegistry
from bz3x_studio.twin.host import DoctorCheck
from bz3x_studio.twin.sdk import SdkInstallError
from tests.conftest import VIN_A, VIN_B


@pytest.fixture
def bundle(tmp_path: Path) -> tuple[Path, Path]:
    """Папка переноса с двумя «архивами» и манифестом на них."""
    root = tmp_path / "perenos"
    android = root / "offline_repo" / "android"
    android.mkdir(parents=True)
    (android / "a.zip").write_bytes(b"archive-a")
    (android / "b.zip").write_bytes(b"archive-b")
    manifest = OfflineManifest(updated_at=utc_now())
    for name in ("a.zip", "b.zip"):
        asset = make_asset(
            root / "offline_repo",
            f"android/{name}",
            kind=AssetKind.ANDROID_TOOL,
            version="1",
            source=f"https://dl.google.com/android/repository/{name}",
            required_by=("twin",),
        )
        manifest = manifest.with_asset(asset)
    manifest_path = tmp_path / "manifest.json"
    save_manifest(manifest_path, manifest)
    return root, manifest_path


class Installed:
    def __init__(self) -> None:
        self.paths: list[str] = []

    def __call__(self, package, sdk_root, cache, host, *, archives_dir=None, progress=None):  # type: ignore[no-untyped-def]
        self.paths.append(package.sdk_path)
        target = sdk_root / package.install_dir
        target.mkdir(parents=True, exist_ok=True)
        return target


@pytest.fixture
def installed(monkeypatch: pytest.MonkeyPatch) -> Installed:
    fake = Installed()
    monkeypatch.setattr(setup_bundle, "install_package", fake)
    return fake


def _run(
    bundle: Path, manifest: Path, home: Path, twin: bool | None = None
) -> list[setup_bundle.SetupStep]:
    layout = DataLayout(root=home)
    layout.ensure()
    return setup_bundle.run_setup(
        bundle,
        layout=layout,
        twin_home=home / "twin",
        manifest_path=manifest,
        twin=twin,
        notify=lambda _text: None,
    )


def _levels(steps: list[setup_bundle.SetupStep]) -> list[str]:
    return [step.level for step in steps]


def _registry_copy(bundle: Path, tmp_path: Path, stamp: str) -> Path:
    source = tmp_path / f"src-{stamp}.sqlite3"
    with VehicleRegistry.open(source) as registry:
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X", model_year=2025)
        target = registry.export_copy(bundle / f"registry-{stamp}.sqlite3")
    return target


def test_without_twin_installs_only_adb(
    bundle: tuple[Path, Path], data_home: Path, installed: Installed, tmp_path: Path
) -> None:
    root, manifest = bundle
    _registry_copy(root, tmp_path, "20261201-1000")
    steps = _run(root, manifest, data_home, twin=False)
    assert _levels(steps) == ["ВНИМАНИЕ", "OK", "OK", "OK", "ПРОПУЩЕНО"]
    assert "автомобилей: 1" in steps[2].text
    assert installed.paths == ["platform-tools"]

    again = _run(root, manifest, data_home, twin=False)
    assert "уже на ноутбуке" in again[2].text


def test_newest_registry_export_wins(bundle: tuple[Path, Path], tmp_path: Path) -> None:
    root, _ = bundle
    _registry_copy(root, tmp_path, "20261201-1000")
    newest = _registry_copy(root, tmp_path, "20261205-0900")
    assert setup_bundle.bundle_registry(root) == newest


def test_second_transfer_adds_new_car(
    bundle: tuple[Path, Path], data_home: Path, installed: Installed, tmp_path: Path
) -> None:
    """Папку перенесли ещё раз с новой машиной: она дописывается, данные ноутбука целы."""
    root, manifest = bundle
    pc = tmp_path / "pc.sqlite3"
    with VehicleRegistry.open(pc) as registry:
        registry.register_vehicle(VIN_A, model_name="Toyota bZ3X", owner_name="Владелец А")
        registry.export_copy(root / "registry-20261201-1000.sqlite3")
    _run(root, manifest, data_home, twin=False)
    with VehicleRegistry.open(pc) as registry:
        registry.register_vehicle(VIN_B, model_name="Toyota bZ3X")
        registry.export_copy(root / "registry-20261205-0900.sqlite3")
    with VehicleRegistry.open(DataLayout(root=data_home).registry_db) as laptop:
        laptop.update_vehicle_details(vehicle_key_for_vin(VIN_A), owner_name="Владелец Б")

    steps = _run(root, manifest, data_home, twin=False)
    assert _levels(steps) == ["ВНИМАНИЕ", "OK", "OK", "ВНИМАНИЕ", "OK", "ПРОПУЩЕНО"]
    assert "новых машин 1; всего 2" in steps[2].text
    assert mask_vin(VIN_A) in steps[3].text
    assert VIN_A not in steps[3].text
    with VehicleRegistry.open(DataLayout(root=data_home).registry_db) as laptop:
        car = laptop.get_vehicle(vehicle_key_for_vin(VIN_A))
        assert car is not None
        assert car.owner_name == "Владелец Б"


def test_damaged_registry_export_does_not_stop_adb(
    bundle: tuple[Path, Path], data_home: Path, installed: Installed
) -> None:
    root, manifest = bundle
    (root / "registry-20261201-1000.sqlite3").write_bytes(b"not a database" * 100)
    steps = _run(root, manifest, data_home, twin=False)
    assert _levels(steps) == ["ВНИМАНИЕ", "OK", "ОШИБКА", "OK", "ПРОПУЩЕНО"]
    assert "не читается" in steps[2].text
    assert installed.paths == ["platform-tools"]


def test_os_litter_is_ignored(
    bundle: tuple[Path, Path], data_home: Path, installed: Installed
) -> None:
    root, manifest = bundle
    for name in (".DS_Store", "._a.zip", "Thumbs.db"):
        (root / "offline_repo" / "android" / name).write_bytes(b"x")
    steps = _run(root, manifest, data_home, twin=False)
    assert steps[1].level == "OK"
    assert steps[2].level == "ПРОПУЩЕНО"  # выгрузки реестра нет


def test_damaged_archive_stops_setup(
    bundle: tuple[Path, Path], data_home: Path, installed: Installed
) -> None:
    root, manifest = bundle
    (root / "offline_repo" / "android" / "b.zip").write_bytes(b"broken")
    (root / "offline_repo" / "android" / "extra.zip").write_bytes(b"x")
    steps = _run(root, manifest, data_home)
    assert _levels(steps) == ["ВНИМАНИЕ", "ОШИБКА"]
    assert "повреждён android/b.zip" in steps[1].text
    assert "лишний android/extra.zip" in steps[1].text
    assert installed.paths == []


def test_missing_offline_repo(tmp_path: Path, data_home: Path) -> None:
    steps = _run(tmp_path / "empty", tmp_path / "manifest.json", data_home)
    assert _levels(steps) == ["ВНИМАНИЕ", "ОШИБКА"]
    assert "целиком" in steps[1].text


def test_adb_install_failure(
    bundle: tuple[Path, Path], data_home: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    def broken(*_args: object, **_kwargs: object) -> Path:
        raise SdkInstallError("архив не совпадает с закреплённым SHA-1")

    monkeypatch.setattr(setup_bundle, "install_package", broken)
    root, manifest = bundle
    steps = _run(root, manifest, data_home)
    assert steps[-1].level == "ОШИБКА"
    assert "SHA-1" in steps[-1].text


def test_auto_skips_twin_on_small_laptop(
    bundle: tuple[Path, Path],
    data_home: Path,
    installed: Installed,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(setup_bundle, "total_memory_bytes", lambda: 8 * 1024**3)
    root, manifest = bundle
    steps = _run(root, manifest, data_home)
    assert steps[-1].level == "ПРОПУЩЕНО"
    assert "памяти 8.0 ГБ" in steps[-1].text
    assert installed.paths == ["platform-tools"]


@pytest.mark.parametrize("doctor_ok", [True, False])
def test_twin_installed_and_checked(
    bundle: tuple[Path, Path],
    data_home: Path,
    installed: Installed,
    monkeypatch: pytest.MonkeyPatch,
    doctor_ok: bool,
) -> None:
    checks = [DoctorCheck("memory", doctor_ok, "есть 32 ГиБ")]
    monkeypatch.setattr(setup_bundle, "run_doctor", lambda *_args: checks)
    root, manifest = bundle
    steps = _run(root, manifest, data_home, twin=True)
    assert installed.paths[:2] == ["platform-tools", "emulator"]
    assert len(installed.paths) == 5  # adb двойника и по образу на каждый профиль
    assert any("профили parity-user и parity-vhal" in step.text for step in steps)
    assert (data_home / "twin" / "avd" / "bz3x-parity-user.avd" / "config.ini").is_file()
    assert (data_home / "twin" / "avd" / "bz3x-parity-vhal.avd" / "config.ini").is_file()
    assert steps[-1].level == ("OK" if doctor_ok else "ПРОПУЩЕНО")


def test_cli_setup_writes_log(
    bundle: tuple[Path, Path],
    data_home: Path,
    installed: Installed,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    monkeypatch.delenv(ENV_TWIN_HOME, raising=False)
    root, manifest = bundle
    log = root / "setup-log.txt"
    args = ["setup", "--bundle", str(root), "--manifest", str(manifest), "--twin", "no"]
    assert main([*args, "--log", str(log)]) == 0
    assert "ГОТОВО" in capsys.readouterr().out
    assert "ГОТОВО" in log.read_text(encoding="utf-8")

    (root / "offline_repo" / "android" / "a.zip").unlink()
    assert main(args) == 1
    assert "нет android/a.zip" in capsys.readouterr().out


def test_button_one_does_not_install_twin_by_default() -> None:
    """Кнопка 1 запускает setup без ключа --twin: на ноутбуке у машины двойник не ставится."""
    args = build_parser().parse_args(["setup", "--bundle", "x"])
    assert args.twin == "no"
