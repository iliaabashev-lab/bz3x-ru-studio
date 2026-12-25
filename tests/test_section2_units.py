"""Раздел 2 ТЗ: шрифты (cmap), флаги пользователей, ветка прошивки, журнал отладки, приёмка,
сверка машины с паспортом, удержание экрана и драйвер USB."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from bz3x_studio.car.device import DebugLog, mask_vins, scrub
from bz3x_studio.car.usb_driver import AdbInterface, driver_hint
from bz3x_studio.contracts.rollback_manifest import LocaleSet, SettingPut
from bz3x_studio.contracts.vehicle_profile import CyrillicCoverage, HeadUnitFacts
from bz3x_studio.introspector.fonts import RUSSIAN_CODEPOINTS, pick_font, russian_coverage
from bz3x_studio.introspector.profile_builder import _flags, firmware_branch
from bz3x_studio.orchestrator import invariants
from bz3x_studio.orchestrator.actions import ActionContext, ActionError
from bz3x_studio.orchestrator.invariants import (
    AUTONOMY,
    LAUNCHER,
    LOCALE,
    InvariantResult,
    Mismatch,
    check_invariants,
    failed_runs,
    take_baseline,
)
from bz3x_studio.orchestrator.preflight import check_live_identity
from bz3x_studio.orchestrator.session import write_session
from tests.conftest import VIN_A
from tests.fake_car import FakeCar
from tests.font_kit import tiny_font

# --- шрифты -------------------------------------------------------------------------------


@pytest.mark.parametrize("container", ["ttf", "true", "otf", "ttc"])
@pytest.mark.parametrize("fmt", [4, 12])
def test_cmap_full_coverage(container: str, fmt: int) -> None:
    data = tiny_font(container=container, fmt=fmt)  # type: ignore[arg-type]
    assert russian_coverage(data).coverage is CyrillicCoverage.FULL


def test_cmap_partial_none_and_broken() -> None:
    without_yo = [code for code in RUSSIAN_CODEPOINTS if code not in (0x401, 0x451)]
    partial = russian_coverage(tiny_font(codes=without_yo))
    assert partial.coverage is CyrillicCoverage.PARTIAL
    assert partial.missing == ("U+0401", "U+0451")
    assert russian_coverage(tiny_font(codes=range(0x41, 0x5B))).coverage is CyrillicCoverage.NONE
    assert russian_coverage(b"\x00\x01\x00\x00broken").coverage is CyrillicCoverage.UNKNOWN
    assert pick_font("DroidSans.ttf NotoSans-Regular.ttf\n") == "NotoSans-Regular.ttf"
    assert pick_font("Other.ttf") is None


# --- флаги пользователей и ветка прошивки ------------------------------------------------


def test_user_flags() -> None:
    assert _flags("104") == ("GUEST", "EPHEMERAL")
    assert _flags("412") == ("ADMIN", "INITIALIZED", "FULL")
    assert _flags("") == ()


@pytest.mark.parametrize(
    ("props", "branch"),
    [
        ({"ro.build.display.id": "GTMC_AY5T_AVNT_S273_260828_16.08_R"}, "S273"),
        ({"ro.build.version.incremental": "eng.S222_20250101"}, "S222"),
        ({"ro.build.description": "x S2731 y"}, None),
        ({"ro.build.display.id": "RKQ1.210420.001"}, None),
    ],
)
def test_firmware_branch(props: dict[str, str], branch: str | None) -> None:
    assert firmware_branch(props) == branch


# --- журнал отладки -----------------------------------------------------------------------


def test_debug_log_scrubs_nested_and_relocates(tmp_path: Path) -> None:
    log = DebugLog(tmp_path / "a" / "debug.jsonl")
    log.write("adb", nested={"list": [f"vin {VIN_A}", {"deep": VIN_A}]}, plain=VIN_A)
    log.relocate(tmp_path / "b" / "debug.jsonl")
    log.write("after", text="ok")
    log.close()
    text = (tmp_path / "b" / "debug.jsonl").read_text(encoding="utf-8")
    assert VIN_A not in text
    assert len(text.splitlines()) == 2
    assert not (tmp_path / "a" / "debug.jsonl").exists()
    assert json.loads(text.splitlines()[0])["nested"]["list"][1]["deep"].startswith("LZZ")


def test_mask_vins_only_valid() -> None:
    assert VIN_A not in mask_vins(f"vin={VIN_A}")
    hash_like = "1GCARVIN123456789"
    assert mask_vins(hash_like) == hash_like, "строка без верной контрольной цифры не VIN"
    assert scrub((VIN_A, 1)) == [mask_vins(VIN_A), 1], "кортеж в JSON уходит списком"


# --- приёмка ------------------------------------------------------------------------------


def test_invariants_detect_locale_and_pick_runs(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    car = FakeCar.android11()
    ctx = ActionContext(car)
    baseline = take_baseline(car, 10, None)
    results = check_invariants(
        ctx, baseline, list, expect_ru=True, overlay_changes=set(), sleep=car.sleep, timeout_s=10
    )
    locale = next(result for result in results if result.key == LOCALE)
    assert not locale.ok, "язык не ru-RU: проверка 1 не проходит"
    assert car.elapsed >= 10, "повторы шли до предела времени"
    runs = [tmp_path / "center", tmp_path / "autonomy"]
    monkeypatch.setattr(invariants, "_writes_locale", lambda path: path.name == "center")
    assert failed_runs(results, runs) == [runs[0]], "язык не закрепился: только его прогон"
    system = [InvariantResult(LAUNCHER, ("лаунчер не работает",))]
    assert failed_runs(system, runs) == runs, "беда у самой системы: откат всего визита"
    autonomy_only = [
        InvariantResult(
            AUTONOMY,
            ("x",),
            (
                Mismatch(
                    runs[1],
                    "autonomy",
                    1,
                    SettingPut(
                        namespace="global", key="ntp_server", value="ntp.msk-ix.ru", user_id=None
                    ),
                    "x",
                ),
            ),
        )
    ]
    assert failed_runs(autonomy_only, runs) == [runs[1]], "сбой только автономности"
    assert LocaleSet(locales=("ru-RU",)).kind == "locale_set"


# --- сверка машины ------------------------------------------------------------------------


def test_live_identity_checks_head_unit_facts() -> None:
    car = FakeCar.android11(props={"ro.boot.slot_suffix": "_b"})
    facts = HeadUnitFacts(
        evidence=("getprop",),
        slot_suffix="_a",
        display_id=car._all_props()["ro.build.display.id"],
    )
    problems = check_live_identity(
        car,
        device_serial=car.serial,
        fingerprint=car.fingerprint,
        driver_user_id=car.current_user,
        head_unit=facts,
    )
    assert len(problems) == 1
    assert "слот A/B _b" in problems[0]


# --- удержание экрана ---------------------------------------------------------------------


def test_write_session_releases_hold_when_preparation_fails(tmp_path: Path) -> None:
    car = FakeCar.android11()
    car.fail["rm -rf /data/local/tmp/bz3x"] = "rm: Read-only file system"
    notes: list[str] = []
    with (
        pytest.raises(ActionError),
        write_session(car, tmp_path / "lease.json", notes.append),
    ):
        pass
    assert ("svc", "power", "stayon", "true") not in car.log, "экран не трогали"
    assert not (tmp_path / "lease.json").exists()
    assert any("не удалена" in note for note in notes), "сбой уборки виден оператору"


def test_write_session_restores_screen_after_error(tmp_path: Path) -> None:
    car = FakeCar.android11()

    def broken_visit() -> None:
        with write_session(car, tmp_path / "lease.json", lambda _text: None):
            assert ("svc", "power", "stayon", "true") in car.log
            raise RuntimeError("обрыв")

    with pytest.raises(RuntimeError, match="обрыв"):
        broken_visit()
    assert ("settings", "delete", "global", "stay_on_while_plugged_in") in car.log
    assert not (tmp_path / "lease.json").exists()


# --- драйвер USB --------------------------------------------------------------------------


def test_driver_hint_without_bundle_folder(tmp_path: Path) -> None:
    broken = [AdbInterface("Android", "USB\\VID_1234", 28)]
    hint = driver_hint(broken, tmp_path / "нет такой папки")
    assert hint is not None
    assert "Автоматический поиск драйверов" in hint
    assert driver_hint([], tmp_path) is None


# --- API машины для каталога ------------------------------------------------------------


def test_catalog_device_sdk_from_latest_passport(
    data_home: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from bz3x_studio.cli_visit import _device_sdk
    from bz3x_studio.paths import ENV_DATA_ROOT

    monkeypatch.setenv(ENV_DATA_ROOT, str(data_home))
    assert _device_sdk(None)[0] == 30, "паспорта нет: Android 11"
    assert _device_sdk(33) == (33, "ключ --device-sdk")
    folder = data_home / "vehicles" / "v-1" / "phase0" / "20261213-100000Z"
    folder.mkdir(parents=True)
    (folder / "profile.json").write_text('{"build": {"sdk_int": 34}}', encoding="utf-8")
    sdk, source = _device_sdk(None)
    assert sdk == 34
    assert "20261213-100000Z" in source
