"""Кнопка 0: проверка прошивки по manifest.txt и запись флешки со сверкой копий."""

from __future__ import annotations

import hashlib
import io
import json
import zipfile
from pathlib import Path

import pytest

from bz3x_studio.firmware import (
    FLAG,
    FirmwareError,
    Volume,
    check_drive,
    load_package,
    prepare_usb,
    verify,
    write_usb,
)

BLOCKS = {"soc.zip": b"soc" * 5000, "vr.zip": b"vr" * 300, "mcu.zip": b"mcu"}


def _manifest(blocks: dict[str, bytes], *, broken: str | None = None) -> bytes:
    ecus = [
        {
            "ecuName": name.removesuffix(".zip"),
            "hash": hashlib.sha256(b"x" if name == broken else data).hexdigest(),
            "targetVersion": "GTMC_AY5T_AVNT_S273_260828_16.08_R",
            "upgradeFile": name,
        }
        for name, data in blocks.items()
    ]
    return json.dumps({"ecus": ecus, "model": ["IC2065"]}).encode()


def _signature(manifest: bytes) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr("manifest.txt", manifest)
        zf.writestr("sig.sig", b"sig")
    return buffer.getvalue()


def _source(tmp_path: Path, *, as_zip: bool = True, broken: str | None = None) -> Path:
    folder = tmp_path / "firmware"
    folder.mkdir()
    manifest = _manifest(BLOCKS, broken=broken)
    files = {**BLOCKS, "manifest.txt": manifest, "manifest.zip": _signature(manifest)}
    if as_zip:
        with zipfile.ZipFile(folder / "GTMC_16.08_R.zip", "w") as zf:
            for name, data in files.items():
                zf.writestr(name, data)
        # Рядом папка модели с одними манифестами, как в legacyref: архив главнее.
        (folder / "IC2065").mkdir()
        (folder / "IC2065" / "manifest.txt").write_bytes(manifest)
    else:
        (folder / "IC2065").mkdir()
        for name, data in files.items():
            (folder / "IC2065" / name).write_bytes(data)
    (folder / FLAG).write_bytes(b'{"number":1}')
    return folder


@pytest.mark.parametrize("as_zip", [True, False])
def test_package_from_zip_or_folder_verifies(tmp_path: Path, as_zip: bool) -> None:
    package, flag = load_package(_source(tmp_path, as_zip=as_zip))
    assert package.model == "IC2065"
    assert [block.ecu for block in package.blocks] == ["soc", "vr", "mcu"]
    assert flag.name == FLAG
    assert verify(package, lambda _: None) == []


def test_damaged_file_is_caught(tmp_path: Path) -> None:
    package, _ = load_package(_source(tmp_path, broken="soc.zip"))
    assert verify(package, lambda _: None) == [
        "soc.zip: сумма не совпала с manifest.txt (файл повреждён или не тот)"
    ]


def test_missing_flag_is_an_error(tmp_path: Path) -> None:
    source = _source(tmp_path)
    (source / FLAG).unlink()
    with pytest.raises(FirmwareError, match=FLAG):
        load_package(source)


def test_drive_checks(tmp_path: Path) -> None:
    package, _ = load_package(_source(tmp_path))
    stick = tmp_path / "stick"
    stick.mkdir()
    big = {**package._size, "soc.zip": 4_809_557_508}
    package._size.update(big)
    fat = Volume(stick, "removable", "FAT32", 10 * 1024**3)
    assert any("exFAT" in p for p in check_drive(package, fat, forbidden=()))
    small = Volume(stick, "removable", "exFAT", 1024**3)
    assert any("свободно" in p for p in check_drive(package, small, forbidden=()))
    ok = Volume(stick, "removable", "exFAT", 16 * 1024**3)
    assert check_drive(package, ok, forbidden=()) == []
    assert any(
        "не флешка" in p or "диск компьютера" in p
        for p in check_drive(package, ok, forbidden=(stick,))
    )


def test_write_usb_copies_and_verifies(tmp_path: Path) -> None:
    package, flag = load_package(_source(tmp_path))
    stick = tmp_path / "stick"
    stick.mkdir()
    (stick / "IC2065").mkdir()
    (stick / "IC2065" / "soc.zip").write_bytes(b"old")
    written = write_usb(package, flag, Volume(stick, "removable", "exFAT", 10**10), lambda _: None)
    assert {path.name for path in written} == {
        "manifest.txt",
        "manifest.zip",
        "soc.zip",
        "vr.zip",
        "mcu.zip",
        FLAG,
    }
    for name, data in BLOCKS.items():
        assert (stick / "IC2065" / name).read_bytes() == data
    assert (stick / FLAG).read_bytes() == flag.read_bytes()
    assert not list(stick.rglob("*.part"))


def test_prepare_usb_refuses_damaged_firmware(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    stick = tmp_path / "stick"
    stick.mkdir()
    monkeypatch.setattr(
        "bz3x_studio.firmware._volume", lambda root: Volume(root, "removable", "exFAT", 10**10)
    )
    with pytest.raises(FirmwareError, match="не прошла проверку"):
        prepare_usb(_source(tmp_path, broken="vr.zip"), stick, forbidden=(), notify=lambda _: None)
    assert not (stick / "IC2065").exists(), "битая прошивка на флешку не пишется"
