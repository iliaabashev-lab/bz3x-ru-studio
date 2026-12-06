"""Чтение APK (AXML, split, архитектуры, GMS) и каталог приложений оффлайн-репозитория."""

from __future__ import annotations

import json
import zipfile
from datetime import datetime
from pathlib import Path

import pytest

from bz3x_studio.apps.apk import (
    ApkError,
    compatibility,
    read_apk,
    read_apk_set,
    select_for_device,
)
from bz3x_studio.apps.catalog import (
    ASSISTANT_PACKAGE,
    CatalogError,
    add_app,
    asset_resolver,
    catalog_path,
    load_catalog,
    verify_app_files,
)
from bz3x_studio.offline_repo import OfflineManifest, verify_repository
from bz3x_studio.orchestrator.actions import ActionError
from tests.apk_builder import (
    ASSISTANT,
    COARSE,
    FINE,
    MIC,
    NAVI,
    NOTIFY,
    Comp,
    assistant_apk,
    build_apk,
    navi_apk,
)
from tests.conftest import NOW


def write(path: Path, data: bytes) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return path


@pytest.mark.parametrize(("utf8", "obfuscate"), [(True, False), (False, False), (True, True)])
def test_manifest_is_read_in_every_string_encoding(
    tmp_path: Path, utf8: bool, obfuscate: bool
) -> None:
    data = build_apk(
        "ru.example.player",
        70_001,
        utf8=utf8,
        obfuscate=obfuscate,
        version_name="7.0.1 бета",
        min_sdk=24,
        target_sdk=33,
        permissions=(MIC, "android.permission.INTERNET"),
        libraries=(("org.apache.http.legacy", False),),
        components=(
            Comp("activity", ".Main", True, actions=("android.intent.action.MAIN",)),
            Comp("service", "ru.example.player.Rec", False, fgs=0x80),
        ),
        abis=("arm64-v8a",),
    )
    info = read_apk(write(tmp_path / "a.apk", data))
    assert (info.package, info.version_code, info.version_name) == (
        "ru.example.player",
        70_001,
        "7.0.1 бета",
    )
    assert (info.min_sdk, info.target_sdk, info.split) == (24, 33, None)
    assert info.permissions == (MIC, "android.permission.INTERNET")
    assert info.libraries == (("org.apache.http.legacy", False),)
    assert info.abis == ("arm64-v8a",)
    main = info.component(".Main")
    assert main is not None
    assert main.exported is True
    assert main.actions == ("android.intent.action.MAIN",)
    service = info.component("ru.example.player.Rec")
    assert service is not None
    assert service.foreground_types == 0x80


def test_split_set_keeps_device_abi_and_density(tmp_path: Path) -> None:
    folder = tmp_path / "set"
    write(folder / "base.apk", build_apk("ru.example.maps", 5))
    for split, abis in (
        ("config.arm64_v8a", ("arm64-v8a",)),
        ("config.x86_64", ("x86_64",)),
        ("config.xxhdpi", ()),
    ):
        write(
            folder / f"split_{split}.apk", build_apk("ru.example.maps", 5, split=split, abis=abis)
        )
    chosen = select_for_device(read_apk_set(folder))
    assert [item.info.split for item in chosen.files] == [None, "config.arm64_v8a", "config.xxhdpi"]
    assert chosen.abis == ("arm64-v8a",)
    assert compatibility(chosen, sdk=30).ok


def test_split_set_without_device_abi_is_refused(tmp_path: Path) -> None:
    folder = tmp_path / "set"
    write(folder / "base.apk", build_apk("ru.example.maps", 5))
    write(folder / "split.apk", build_apk("ru.example.maps", 5, split="config.x86", abis=("x86",)))
    result = compatibility(read_apk_set(folder), sdk=30)
    assert any("архитектуру" in problem for problem in result.problems)


def test_compatibility_problems_and_warnings(tmp_path: Path) -> None:
    def check(name: str, data: bytes) -> tuple[tuple[str, ...], tuple[str, ...]]:
        found = compatibility(read_apk_set(write(tmp_path / name, data)), sdk=30)
        return found.problems, found.warnings

    problems, _ = check("new.apk", build_apk("ru.a.b", 1, min_sdk=31))
    assert problems == ("нужен Android API 31, в машине API 30",)
    problems, _ = check("pre.apk", build_apk("ru.a.c", 1, min_sdk="Tiramisu"))
    assert "предварительную" in problems[0]
    problems, _ = check(
        "gms.apk", build_apk("ru.a.d", 1, libraries=(("com.google.android.maps", True),))
    )
    assert "GMS" in problems[0]
    problems, warnings = check(
        "opt.apk", build_apk("ru.a.e", 1, libraries=(("com.google.x", False),))
    )
    assert problems == ()
    assert "необязательна" in warnings[0]
    problems, _ = check("x86.apk", build_apk("ru.a.f", 1, abis=("x86", "x86_64")))
    assert "процессор машины arm64-v8a" in problems[0]
    _, warnings = check("navi.apk", navi_apk())
    assert any("Google Play" in item for item in warnings)


def test_broken_files_are_reported_not_crashed(tmp_path: Path) -> None:
    with pytest.raises(ApkError, match="не ZIP"):
        read_apk(write(tmp_path / "text.apk", b"not a zip"))
    empty = tmp_path / "empty.apk"
    with zipfile.ZipFile(empty, "w") as archive:
        archive.writestr("classes.dex", b"dex")
    with pytest.raises(ApkError, match="нет AndroidManifest"):
        read_apk(empty)
    plain = tmp_path / "plain.apk"
    with zipfile.ZipFile(plain, "w") as archive:
        archive.writestr("AndroidManifest.xml", b'<?xml version="1.0"?><manifest/>')
    with pytest.raises(ApkError, match="не в двоичном формате"):
        read_apk(plain)
    good = build_apk("ru.a.b", 1)
    with zipfile.ZipFile(write(tmp_path / "good.apk", good)) as archive:
        manifest = archive.read("AndroidManifest.xml")
    cut = tmp_path / "cut.apk"
    with zipfile.ZipFile(cut, "w") as archive:
        archive.writestr("AndroidManifest.xml", manifest[: len(manifest) // 2])
    with pytest.raises(ApkError):
        read_apk(cut)


def test_split_set_rules(tmp_path: Path) -> None:
    two = tmp_path / "two"
    write(two / "a.apk", build_apk("ru.a.b", 1))
    write(two / "b.apk", build_apk("ru.a.b", 1))
    with pytest.raises(ApkError, match="один базовый"):
        read_apk_set(two)
    mixed = tmp_path / "mixed"
    write(mixed / "base.apk", build_apk("ru.a.b", 1))
    write(mixed / "split.apk", build_apk("ru.a.b", 2, split="config.ru"))
    with pytest.raises(ApkError, match="версии 2"):
        read_apk_set(mixed)


# --- каталог ------------------------------------------------------------------------------


def test_regular_app_is_copied_and_pinned(tmp_path: Path) -> None:
    repo = tmp_path / "offline_repo"
    source = write(tmp_path / "Яндекс Навигатор 8.12.apk", navi_apk())
    app = add_app(repo, source, now=NOW)
    assert app.files[0].path == f"apps/{NAVI}/812/base.apk"
    assert (repo / app.files[0].path).read_bytes() == source.read_bytes()
    assert set(app.grants) == {FINE, COARSE, MIC, NOTIFY}
    assert app.grants_for(30) == (FINE, COARSE, MIC)
    assert NOTIFY in app.grants_for(33)
    assert app.background
    assert app.launch is None
    assert any("Google Play" in item for item in app.warnings)
    catalog = load_catalog(repo)
    assert catalog.app(NAVI) == app
    assert verify_app_files(repo, app) == []
    resolve = asset_resolver(repo, catalog)
    assert resolve(app.files[0].sha256) == repo / app.files[0].path
    with pytest.raises(ActionError, match="нет в каталоге"):
        resolve("0" * 64)
    (repo / app.files[0].path).write_bytes(b"broken")
    assert verify_app_files(repo, app) == [f"файл {app.files[0].path} изменён или повреждён"]


def test_assistant_with_and_without_cluster_bridge(tmp_path: Path) -> None:
    repo = tmp_path / "offline_repo"
    full = add_app(repo, write(tmp_path / "a.apk", assistant_apk()), assistant=True, now=NOW)
    assert full.launch == f"{ASSISTANT}/.MainActivity"
    assert full.listener == f"{ASSISTANT}/.cluster.NavListener"
    assert full.cluster_activity == f"{ASSISTANT}/.cluster.ClusterActivity"
    assert full.grants == (MIC,)
    bare = add_app(
        repo, write(tmp_path / "b.apk", assistant_apk(4, bridge=False)), assistant=True, now=NOW
    )
    assert bare.listener is None
    assert any("модуль 2 будет пропущен" in item for item in bare.warnings)
    assert load_catalog(repo).assistant == bare, "новая версия заменяет старую запись"


@pytest.mark.parametrize(
    ("data", "assistant", "message"),
    [
        (assistant_apk(mic=False), True, "RECORD_AUDIO"),
        (assistant_apk(), False, "ключом --assistant"),
        (build_apk("ru.example.x", 1), True, "ключом --assistant"),
        (build_apk("com.gac.radio", 1), False, "производителя"),
        (build_apk("ru.example.y", 1, min_sdk=33), False, "API 33"),
    ],
)
def test_refused_sets(tmp_path: Path, data: bytes, assistant: bool, message: str) -> None:
    repo = tmp_path / "offline_repo"
    with pytest.raises(CatalogError, match=message):
        add_app(repo, write(tmp_path / "x.apk", data), assistant=assistant, now=NOW)
    assert not catalog_path(repo).exists(), "отказ не пишет каталог"


def test_corrupted_catalog_stops_work(tmp_path: Path) -> None:
    repo = tmp_path / "offline_repo"
    write(catalog_path(repo), json.dumps({"schema_version": "1.0", "apps": [{"x": 1}]}).encode())
    with pytest.raises(CatalogError, match="повреждён"):
        load_catalog(repo)


def test_offline_verify_leaves_apps_to_catalog(tmp_path: Path) -> None:
    repo = tmp_path / "offline_repo"
    add_app(repo, write(tmp_path / "n.apk", navi_apk()), now=NOW)
    manifest = OfflineManifest(updated_at=datetime(2026, 12, 6, tzinfo=NOW.tzinfo))
    assert verify_repository(repo, manifest).ok
    write(repo / "stray.bin", b"x")
    assert verify_repository(repo, manifest).unexpected == ("stray.bin",)
    assert ASSISTANT_PACKAGE == ASSISTANT
