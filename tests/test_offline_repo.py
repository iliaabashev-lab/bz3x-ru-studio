from __future__ import annotations

import hashlib
from pathlib import Path

import pytest
from pydantic import ValidationError

from bz3x_studio.offline_repo import (
    AssetKind,
    OfflineAsset,
    OfflineManifest,
    load_manifest,
    make_asset,
    save_manifest,
    verify_repository,
)
from tests.conftest import NOW

PROJECT_MANIFEST = Path(__file__).resolve().parents[1] / "offline_repo" / "manifest.json"


def _write(repo: Path, relpath: str, data: bytes) -> None:
    path = repo / relpath
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def _manifest(repo: Path, *relpaths: str) -> OfflineManifest:
    manifest = OfflineManifest(updated_at=NOW)
    for relpath in relpaths:
        manifest = manifest.with_asset(
            make_asset(
                repo,
                relpath,
                kind=AssetKind.APK,
                version="1.0",
                source="https://example.org/app.apk",
                required_by=("stage4",),
            ),
            now=NOW,
        )
    return manifest


def test_verify_ok(tmp_path: Path) -> None:
    _write(tmp_path, "apk/b.apk", b"bbb")
    _write(tmp_path, "apk/a.apk", b"aaa")
    manifest = _manifest(tmp_path, "apk/b.apk", "apk/a.apk")
    assert [asset.path for asset in manifest.assets] == ["apk/a.apk", "apk/b.apk"]
    report = verify_repository(tmp_path, manifest)
    assert report.ok
    assert report.checked == 2


def test_verify_detects_changes(tmp_path: Path) -> None:
    _write(tmp_path, "apk/a.apk", b"aaa")
    _write(tmp_path, "apk/b.apk", b"bbb")
    manifest = _manifest(tmp_path, "apk/a.apk", "apk/b.apk")
    _write(tmp_path, "apk/a.apk", b"aab")
    (tmp_path / "apk" / "b.apk").unlink()
    _write(tmp_path, "apk/c.apk", b"ccc")
    report = verify_repository(tmp_path, manifest)
    assert not report.ok
    assert report.mismatched == ("apk/a.apk",)
    assert report.missing == ("apk/b.apk",)
    assert report.unexpected == ("apk/c.apk",)
    assert "ожидалось 3 байт" in report.details["apk/a.apk"]


def test_kind_filter_skips_unexpected_scan(tmp_path: Path) -> None:
    _write(tmp_path, "apk/a.apk", b"aaa")
    manifest = _manifest(tmp_path, "apk/a.apk")
    _write(tmp_path, "fonts/x.ttf", b"x")
    assert verify_repository(tmp_path, manifest, only_kinds={AssetKind.APK}).ok
    assert verify_repository(tmp_path, manifest, only_kinds={AssetKind.FONT}).checked == 0


def test_upstream_sha1_is_verified(tmp_path: Path) -> None:
    _write(tmp_path, "tools/x.zip", b"payload")
    sha1 = hashlib.sha1(b"payload", usedforsecurity=False).hexdigest()
    asset = make_asset(
        tmp_path,
        "tools/x.zip",
        kind=AssetKind.ANDROID_TOOL,
        version="1",
        source="https://dl.google.com/android/repository/x.zip",
        required_by=("twin",),
        upstream_sha1=sha1,
    )
    assert asset.upstream_sha1 == sha1
    with pytest.raises(ValueError, match="SHA-1"):
        make_asset(
            tmp_path,
            "tools/x.zip",
            kind=AssetKind.ANDROID_TOOL,
            version="1",
            source="https://dl.google.com/android/repository/x.zip",
            required_by=("twin",),
            upstream_sha1="0" * 40,
        )


def test_manifest_save_load_roundtrip(tmp_path: Path) -> None:
    _write(tmp_path, "apk/a.apk", b"aaa")
    manifest = _manifest(tmp_path, "apk/a.apk")
    path = tmp_path / "manifest.json"
    save_manifest(path, manifest)
    assert b"\r\n" not in path.read_bytes()
    assert load_manifest(path) == manifest


def test_manifest_rejects_unsorted_and_case_duplicates(tmp_path: Path) -> None:
    _write(tmp_path, "a.apk", b"a")
    _write(tmp_path, "b.apk", b"b")
    one = make_asset(
        tmp_path, "a.apk", kind=AssetKind.APK, version="1", source="s", required_by=("x",)
    )
    two = make_asset(
        tmp_path, "b.apk", kind=AssetKind.APK, version="1", source="s", required_by=("x",)
    )
    with pytest.raises(ValidationError, match="по алфавиту"):
        OfflineManifest(updated_at=NOW, assets=(two, one))
    upper = one.model_copy(update={"path": "A.apk"})
    with pytest.raises(ValidationError, match="повторяются"):
        OfflineManifest(updated_at=NOW, assets=(upper, one))


@pytest.mark.parametrize("relpath", ["../x.apk", "a/../../x.apk", "/abs.apk", "a\\b.apk", "a//b"])
def test_asset_paths_stay_inside_repo(relpath: str) -> None:
    with pytest.raises(ValidationError):
        OfflineAsset(
            path=relpath,
            kind=AssetKind.APK,
            version="1",
            sha256="0" * 64,
            size_bytes=1,
            source="s",
            required_by=("x",),
        )


def test_project_manifest_is_valid() -> None:
    manifest = load_manifest(PROJECT_MANIFEST)
    for asset in manifest.assets:
        assert asset.upstream_sha1 is not None or asset.kind is not AssetKind.ANDROID_TOOL
