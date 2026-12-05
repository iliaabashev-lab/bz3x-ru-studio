from __future__ import annotations

import json
from pathlib import Path

import pytest

from bz3x_studio.cli import ENV_TWIN_HOME, main
from bz3x_studio.identity import vehicle_key_for_vin
from bz3x_studio.paths import ENV_DATA_ROOT
from tests.conftest import VIN_A, make_profile


@pytest.fixture
def home(data_home: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    monkeypatch.delenv(ENV_TWIN_HOME, raising=False)
    return data_home


def test_vin_command(capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["vin", VIN_A.lower()]) == 0
    out = capsys.readouterr().out
    assert vehicle_key_for_vin(VIN_A) in out
    assert "сходится" in out
    broken = VIN_A[:8] + ("1" if VIN_A[8] != "1" else "2") + VIN_A[9:]
    assert main(["vin", broken]) == 2
    assert main(["vin", "123"]) == 2
    assert "Ошибка" in capsys.readouterr().out


def test_registry_flow(home: Path, tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["registry", "list"]) == 0
    assert "Реестр пуст" in capsys.readouterr().out
    args = ["registry", "add-vehicle", "--vin", VIN_A, "--model", "Toyota bZ3X", "--year", "2025"]
    assert main([*args, "--color", "белый"]) == 0
    assert main([*args, "--color", "белый"]) == 0
    assert main([*args, "--color", "синий"]) == 2
    assert main(["registry", "list"]) == 0
    out = capsys.readouterr().out
    assert "белый" in out
    exported = tmp_path / "export" / "registry.sqlite3"
    assert main(["registry", "export", str(exported)]) == 0
    assert exported.is_file()
    assert main(["registry", "history", vehicle_key_for_vin(VIN_A)]) == 0
    assert "Визитов пока нет" in capsys.readouterr().out
    assert main(["registry", "import", str(exported)]) == 2
    assert "поверх" in capsys.readouterr().out


def test_paths_command(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["paths"]) == 0
    out = capsys.readouterr().out
    assert str(home) in out
    assert (home / "logs").is_dir()


def test_schemas_check(capsys: pytest.CaptureFixture[str], tmp_path: Path) -> None:
    project_schemas = Path(__file__).resolve().parents[1] / "schemas"
    assert main(["schemas", "check", "--dir", str(project_schemas)]) == 0
    assert main(["schemas", "check", "--dir", str(tmp_path)]) == 1
    assert main(["schemas", "export", "--dir", str(tmp_path)]) == 0
    assert main(["schemas", "check", "--dir", str(tmp_path)]) == 0


def test_offline_add_and_verify(
    home: Path, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    repo = tmp_path / "repo"
    (repo / "fonts").mkdir(parents=True)
    (repo / "fonts" / "Inter.ttf").write_bytes(b"font")
    manifest = tmp_path / "manifest.json"
    manifest.write_text(
        json.dumps({"schema_version": "1.0", "updated_at": "2026-12-06T00:00:00Z", "assets": []}),
        encoding="utf-8",
    )
    common = ["--manifest", str(manifest), "--repo", str(repo)]
    assert main(["offline", "verify", *common]) == 1
    assert "Лишний файл: fonts/Inter.ttf" in capsys.readouterr().out
    add = ["offline", "add", "fonts/Inter.ttf", "--kind", "font", "--version", "4.0"]
    assert (
        main([*add, "--source", "https://rsms.me/inter", "--required-by", "stage3", *common]) == 0
    )
    assert main(["offline", "verify", *common]) == 0
    (repo / "fonts" / "Inter.ttf").write_bytes(b"tampered")
    assert main(["offline", "verify", *common]) == 1
    assert "Не совпадает" in capsys.readouterr().out


def test_twin_render_without_sdk(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["twin", "render", "--profile", "parity-user"]) == 0
    out = capsys.readouterr().out
    assert "синтетические" in out
    assert (home / "twin" / "avd" / "bz3x-parity-user.ini").is_file()


def test_twin_render_with_vehicle_profile(
    home: Path, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    passport = tmp_path / "passport.json"
    passport.write_text(make_profile().model_dump_json(), encoding="utf-8")
    assert main(["twin", "render", "--vehicle-profile", str(passport)]) == 0
    config = (home / "twin" / "avd" / "bz3x-parity-user.avd" / "config.ini").read_text(
        encoding="utf-8"
    )
    assert "hw.lcd.width=2560\n" in config
    assert "синтетические" not in capsys.readouterr().out


def test_twin_home_override(home: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    twin_home = tmp_path / "twin-on-d"
    monkeypatch.setenv(ENV_TWIN_HOME, str(twin_home))
    assert main(["twin", "render"]) == 0
    assert (twin_home / "avd" / "bz3x-parity-user.ini").is_file()


def test_low_voltage_fault_needs_no_adb(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["twin", "fault", "low-voltage", "on"]) == 0
    voltage = home / "twin" / "state" / "voltage_12v.txt"
    assert voltage.read_text(encoding="utf-8") == "12.50\n"
    assert main(["twin", "fault", "low-voltage", "on", "--value", "11.9"]) == 0
    assert voltage.read_text(encoding="utf-8") == "11.90\n"
    assert main(["twin", "fault", "low-voltage", "off"]) == 0
    assert voltage.read_text(encoding="utf-8") == ""


def test_adb_faults_need_sdk(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["twin", "fault", "thermal-severe", "on"]) == 2
    assert "sdk-install" in capsys.readouterr().out


def test_vhal_fault_needs_vhal_profile(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["twin", "fault", "vehicle-moving", "on", "--profile", "parity-user"]) == 2
    assert "parity-vhal" in capsys.readouterr().out


def test_doctor_without_sdk(home: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert main(["twin", "doctor"]) == 1
    out = capsys.readouterr().out
    assert "FAIL emulator" in out
    assert "sdk-install" in out


def test_ram_override_for_ci(home: Path) -> None:
    assert main(["twin", "render", "--ram-mb", "4096"]) == 0
    config = (home / "twin" / "avd" / "bz3x-parity-user.avd" / "config.ini").read_text(
        encoding="utf-8"
    )
    assert "hw.ramSize=4096\n" in config
    assert main(["twin", "render", "--ram-mb", "512"]) == 2
