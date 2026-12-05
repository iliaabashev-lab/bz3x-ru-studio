from __future__ import annotations

import hashlib
import io
import stat
import sys
import urllib.request
import zipfile
from pathlib import Path
from typing import Any

import pytest

from bz3x_studio.twin.catalog import HostArch, HostOs, SdkArchive, SdkPackage
from bz3x_studio.twin.sdk import (
    PIN_FILE,
    SdkInstallError,
    download,
    extract_archive,
    install_package,
    is_installed,
)

URL = "https://dl.google.com/android/repository/platform-tools_r99.0.0-test.zip"
HOST: tuple[HostOs, HostArch] = ("linux", "x64")


def _zip(entries: dict[str, bytes], executable: tuple[str, ...] = ()) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as bundle:
        for name, data in entries.items():
            info = zipfile.ZipInfo(name)
            mode = 0o755 if name in executable else 0o644
            info.external_attr = (stat.S_IFREG | mode) << 16
            bundle.writestr(info, data)
    return buffer.getvalue()


def _package(payload: bytes, revision: str = "99.0.0") -> SdkPackage:
    archive = SdkArchive(
        host_os=None,
        host_arch=None,
        url=URL,
        sha1=hashlib.sha1(payload, usedforsecurity=False).hexdigest(),
        size=len(payload),
    )
    return SdkPackage(
        sdk_path="platform-tools",
        revision=revision,
        install_dir="platform-tools",
        archives=(archive,),
    )


PAYLOAD = _zip(
    {"platform-tools/adb": b"#!/bin/sh\necho adb\n", "platform-tools/NOTICE.txt": b"license"},
    executable=("platform-tools/adb",),
)


def test_install_from_local_archive(tmp_path: Path) -> None:
    archives = tmp_path / "archives"
    archives.mkdir()
    (archives / "platform-tools_r99.0.0-test.zip").write_bytes(PAYLOAD)
    package = _package(PAYLOAD)
    sdk_root = tmp_path / "sdk"
    target = install_package(package, sdk_root, tmp_path / "cache", HOST, archives_dir=archives)
    assert (target / "adb").read_bytes() == b"#!/bin/sh\necho adb\n"
    assert (sdk_root / "platforms").is_dir()
    assert is_installed(sdk_root, package)
    assert (target / PIN_FILE).is_file()
    if sys.platform != "win32":
        assert (target / "adb").stat().st_mode & 0o111
    assert not list((sdk_root / ".staging").iterdir())
    # Повторный запуск ничего не делает.
    assert (
        install_package(package, sdk_root, tmp_path / "cache", HOST, archives_dir=archives)
        == target
    )


def test_new_revision_keeps_old_copy(tmp_path: Path) -> None:
    archives = tmp_path / "archives"
    archives.mkdir()
    sdk_root = tmp_path / "sdk"
    old = _zip({"platform-tools/adb": b"old"})
    (archives / "platform-tools_r99.0.0-test.zip").write_bytes(old)
    install_package(_package(old, "98.0.0"), sdk_root, tmp_path / "c", HOST, archives_dir=archives)
    (archives / "platform-tools_r99.0.0-test.zip").write_bytes(PAYLOAD)
    install_package(_package(PAYLOAD), sdk_root, tmp_path / "c", HOST, archives_dir=archives)
    kept = [p for p in sdk_root.iterdir() if p.name.startswith("platform-tools.old-")]
    assert len(kept) == 1
    assert (kept[0] / "adb").read_bytes() == b"old"


def test_local_archive_with_wrong_hash_is_refused(tmp_path: Path) -> None:
    archives = tmp_path / "archives"
    archives.mkdir()
    (archives / "platform-tools_r99.0.0-test.zip").write_bytes(PAYLOAD + b"x")
    with pytest.raises(SdkInstallError, match="SHA-1"):
        install_package(
            _package(PAYLOAD), tmp_path / "sdk", tmp_path / "c", HOST, archives_dir=archives
        )


@pytest.mark.parametrize(
    "name", ["../evil.txt", "/abs/evil.txt", "C:/evil.txt", "a/../../evil.txt"]
)
def test_unsafe_archive_members_refused(tmp_path: Path, name: str) -> None:
    bad = tmp_path / "bad.zip"
    bad.write_bytes(_zip({name: b"x"}))
    with pytest.raises(SdkInstallError, match="небезопасный"):
        extract_archive(bad, tmp_path / "out")


def test_archive_needs_single_root(tmp_path: Path) -> None:
    bad = tmp_path / "two.zip"
    bad.write_bytes(_zip({"a/x": b"1", "b/y": b"2"}))
    with pytest.raises(SdkInstallError, match="одна корневая"):
        extract_archive(bad, tmp_path / "out")


class _Response(io.BytesIO):
    def __init__(self, data: bytes, status: int) -> None:
        super().__init__(data)
        self.status = status

    def __enter__(self) -> _Response:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


def test_download_resumes_after_break(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    archive = _package(PAYLOAD).archives[0]
    destination = tmp_path / "cache" / archive.filename
    destination.parent.mkdir()
    half = len(PAYLOAD) // 2
    destination.with_name(destination.name + ".part").write_bytes(PAYLOAD[:half])
    seen: list[str | None] = []

    def fake_urlopen(request: urllib.request.Request, timeout: float) -> Any:
        seen.append(request.get_header("Range"))
        return _Response(PAYLOAD[half:], 206)

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    progress: list[tuple[int, int]] = []
    result = download(archive, destination, lambda done, total: progress.append((done, total)))
    assert result.read_bytes() == PAYLOAD
    assert seen == [f"bytes={half}-"]
    assert progress[-1] == (len(PAYLOAD), len(PAYLOAD))


def test_download_restarts_when_server_ignores_range(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    archive = _package(PAYLOAD).archives[0]
    destination = tmp_path / archive.filename
    destination.with_name(destination.name + ".part").write_bytes(b"garbage")
    monkeypatch.setattr(urllib.request, "urlopen", lambda request, timeout: _Response(PAYLOAD, 200))
    assert download(archive, destination).read_bytes() == PAYLOAD


def test_corrupted_download_is_set_aside(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    archive = _package(PAYLOAD).archives[0]
    destination = tmp_path / archive.filename
    damaged = bytes(len(PAYLOAD))
    monkeypatch.setattr(urllib.request, "urlopen", lambda request, timeout: _Response(damaged, 200))
    with pytest.raises(SdkInstallError, match="контрольная сумма"):
        download(archive, destination)
    assert not destination.exists()
    assert len(list(tmp_path.glob("*.bad-*"))) == 1


def test_only_google_repository_urls_accepted() -> None:
    with pytest.raises(ValueError, match="pattern"):
        SdkArchive(
            host_os=None, host_arch=None, url="file:///etc/passwd.zip", sha1="0" * 40, size=1
        )
    with pytest.raises(ValueError, match="pattern"):
        SdkArchive(
            host_os=None,
            host_arch=None,
            url="https://evil.example/android/repository/x.zip",
            sha1="0" * 40,
            size=1,
        )
