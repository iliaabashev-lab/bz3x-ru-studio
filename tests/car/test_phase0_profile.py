"""Фаза 0, проба возможностей и паспорт на двух профилях: Android 11 (машина) и 14 (двойник)."""

from __future__ import annotations

import json
import shutil
import subprocess
from collections.abc import Callable, Sequence
from dataclasses import replace
from pathlib import Path

import pytest

from bz3x_studio.car.attest import OperatorAnswers, ask_answers, load_answers
from bz3x_studio.car.parsers import (
    parse_audio,
    parse_display_details,
    parse_occupant_displays,
    parse_vhal_value,
)
from bz3x_studio.car.phase0 import (
    RUSSIAN_LINES,
    STOCK_RUSSIAN_SCRIPT,
    capabilities,
    capability_lines,
    run_phase0,
    save_phase0,
)
from bz3x_studio.contracts.vehicle_profile import ClusterScenario, VinSource
from bz3x_studio.introspector.profile_builder import (
    BuiltProfile,
    ProfileBuildError,
    build_profile,
)
from bz3x_studio.twin.runner import CommandResult
from tests.conftest import NOW, VIN_A, VIN_B
from tests.fake_car import FakeCar, FakeUser

ANSWERS = OperatorAnswers(
    operator="Оператор 1",
    ready=True,
    voltage_12v=13.6,
    seat_memory_ok=True,
    face_id_ok=True,
    keys_ok=True,
    ota_auto_update_off=True,
    no_pending_update=True,
    answered_at=NOW,
)


def passport(
    car: FakeCar,
    *,
    answers: OperatorAnswers = ANSWERS,
    vin: str = VIN_A,
    hide_list: tuple[str, ...] = (),
    planned_install_bytes: int = 0,
    trust_vhal_vin: bool = True,
) -> BuiltProfile:
    probes = run_phase0(car)
    return build_profile(
        probes,
        capabilities(probes),
        answers,
        registry_vin=vin,
        hide_list=hide_list,
        planned_install_bytes=planned_install_bytes,
        captured_at=NOW,
        trust_vhal_vin=trust_vhal_vin,
    )


PROFILES = [FakeCar.android11, FakeCar.android14]


@pytest.mark.parametrize("make", PROFILES)
def test_phase0_reads_only_and_finds_driver_user(make: Callable[[], FakeCar]) -> None:
    car = make()
    probes = run_phase0(car)
    assert car.writes() == [], "Фаза 0 только читает"
    caps = capabilities(probes)
    assert caps.driver_user_id == 10, "водитель берётся из am get-current-user, не user 0"
    assert probes["packages_driver"].argv[-2:] == ("--user", "10")
    assert caps.uid == 2000
    assert caps.selinux == "Enforcing"
    assert caps.build_type == "user"
    assert caps.problems() == []
    assert caps.can_hide is True
    assert caps.can_install is True
    assert caps.has_sha256sum
    assert caps.data_free_bytes == 20 * 1024**3


def test_android11_passport_is_qnx_cluster_and_operator_vin() -> None:
    built = passport(FakeCar.android11(), hide_list=("com.example.music", "com.gac.media"))
    profile = built.profile
    assert profile.build.sdk_int == 30
    assert profile.build.oem_branch == "S502"
    assert profile.users.driver_user_id == 10
    assert profile.users.headless_system_user_mode
    assert profile.slots.ab_update
    assert profile.slots.current_slot == "_a"
    assert profile.identity.vin_source is VinSource.OPERATOR_DOCUMENT
    assert profile.displays.scenario is ClusterScenario.B_QNX_ISOLATED
    assert profile.displays.center.width_px == 2560
    assert profile.displays.center.physical_diagonal_in == 14.6
    assert profile.overlays.fabricated_overlays.value == "absent", "на Android 11 их нет"
    assert profile.power.gear is not None
    assert profile.power.gear.name == "PARK"
    assert profile.write_blockers() == []
    music = profile.package("com.example.music")
    assert music is not None
    assert music.hide_confirmation == "att-hide-list"
    gac = profile.package("com.gac.media")
    assert gac is not None
    assert gac.hide_confirmation is None, "пакеты GAC не скрываются даже по списку"
    assert any("производителя" in note for note in built.notes)


@pytest.mark.parametrize("make", PROFILES)
def test_framework_package_android_is_in_passport(make: Callable[[], FakeCar]) -> None:
    """Пакет фреймворка называется android, без точки: паспорт его принимает и не скрывает."""
    framework = passport(make(), hide_list=("android",)).profile.package("android")
    assert framework is not None
    assert framework.system
    assert framework.hide_confirmation is None


def test_odd_package_name_is_skipped_not_fatal() -> None:
    """Строку pm с именем, которое паспорт не примет, сборщик пропускает с пометкой."""
    car = FakeCar.android11()
    car.add_package("com.vendor.плеер", 10, 0, system=True)
    built = passport(car)
    assert built.profile.package("com.vendor.плеер") is None
    assert any("необычным именем" in note for note in built.notes)


def test_android14_passport_reads_vin_and_android_cluster() -> None:
    car = FakeCar.android14(vin=VIN_A)
    profile = passport(car).profile
    assert profile.build.sdk_int == 34
    assert profile.identity.vin_source is VinSource.VHAL_INFO_VIN
    assert profile.displays.scenario is ClusterScenario.A_ANDROID_DISPLAY
    cluster = [d for d in profile.displays.android_displays if d.role.value == "cluster"]
    assert [d.display_id for d in cluster] == [2], "дисплей приборки из зон, а не display 0"
    assert profile.power.gear is not None


def test_other_car_vin_stops_passport() -> None:
    with pytest.raises(ProfileBuildError, match="не та машина"):
        passport(FakeCar.android14(vin=VIN_B))


def test_twin_vin_is_not_trusted_when_asked() -> None:
    profile = passport(FakeCar.android14(vin=VIN_B), trust_vhal_vin=False).profile
    assert profile.identity.vin_source is VinSource.OPERATOR_DOCUMENT


def test_operator_no_answers_block_writing() -> None:
    answers = replace(ANSWERS, ready=False, voltage_12v=None, ota_auto_update_off=False)
    codes = {
        b.code for b in passport(FakeCar.android11(), answers=answers).profile.write_blockers()
    }
    assert {"not_ready", "power_source", "ota_auto_update"} <= codes


def test_low_data_blocks_writing() -> None:
    car = FakeCar.android11(data_free_kib=3 * 1024**2)
    built = passport(car, planned_install_bytes=1024**3)
    assert "storage_reserve" in {b.code for b in built.profile.write_blockers()}


def test_closed_permissions_are_reported_not_guessed() -> None:
    car = FakeCar.android11()
    car.shell_permissions = frozenset({"android.permission.DUMP"})
    caps = capabilities(run_phase0(car))
    assert caps.can_hide is False
    assert caps.can_install is False
    assert caps.can_write_settings is False
    lines = capability_lines(caps)
    assert any(level == "ВНИМАНИЕ" and "pm hide" in text for level, text in lines)


def test_guest_and_restrictions_are_warnings_not_stop() -> None:
    """Эфемерный гость и no_install_apps: это предупреждения, Фаза 0 не падает и не ставит СТОП."""
    car = FakeCar.android11()
    # Водитель — эфемерный гость: FLAG_GUEST 0x4 | FLAG_EPHEMERAL 0x100 | FLAG_INITIALIZED 0x10.
    car.users = [FakeUser(0, "System", "813"), FakeUser(10, "Guest", "114")]
    car.user_restrictions = {10: {"no_install_apps", "no_debugging_features"}}
    caps = capabilities(run_phase0(car))
    assert caps.driver_is_guest
    assert caps.driver_is_ephemeral
    assert "no_install_apps" in caps.driver_restrictions
    assert caps.problems() == [], "гостевой профиль — предупреждение, не СТОП"
    warnings = caps.warnings()
    assert any("эфемерный гост" in text for text in warnings), warnings
    assert any("no_install_apps" in text for text in warnings), warnings


def test_permanent_driver_has_no_guest_warning() -> None:
    """Обычный постоянный водитель: ни флага гостя, ни предупреждения о госте."""
    caps = capabilities(run_phase0(FakeCar.android11()))
    assert not caps.driver_is_guest
    assert not caps.driver_is_ephemeral
    assert not any("гост" in text for text in caps.warnings())


def test_timeouts_and_lost_link_do_not_crash_phase0() -> None:
    car = FakeCar.android11(timeout={"dumpsys audio"})
    probes = run_phase0(car)
    assert probes["audio"].returncode == -1
    assert "нет ответа" in probes["audio"].stderr
    lost = FakeCar.android11(lose_link_at=0)
    caps = capabilities(run_phase0(lost))
    assert caps.problems(), "без связи паспорт не собирается"
    with pytest.raises(ProfileBuildError):
        build_profile(run_phase0(lost), caps, ANSWERS, registry_vin=VIN_A, captured_at=NOW)


def test_save_phase0_keeps_raw_and_hashes(tmp_path: Path) -> None:
    probes = run_phase0(FakeCar.android11())
    index = save_phase0(probes, tmp_path)
    assert (tmp_path / "raw" / "getprop.txt").is_file()
    assert '"stdout_sha256"' in index.read_text(encoding="utf-8")


def test_answers_round_trip(tmp_path: Path) -> None:
    path = tmp_path / "answers.json"
    path.write_text(ANSWERS.to_json(), encoding="utf-8")
    assert load_answers(path) == ANSWERS


def test_unchecked_owner_data_warns_but_allows_writing(tmp_path: Path) -> None:
    """Проверки владельца запись не запрещают; неисправное до визита попадает в отчёт."""
    unchecked = replace(ANSWERS, seat_memory_ok=None, face_id_ok=None, keys_ok=None)
    built = passport(FakeCar.android11(), answers=unchecked)
    assert built.profile.write_blockers() == []
    assert built.profile.broken_before() == []
    assert built.profile.attestation("att-face").result.value == "unchecked"
    assert any("не смог проверить" in note and "Face ID" in note for note in built.notes)
    path = tmp_path / "answers.json"
    path.write_text(unchecked.to_json(), encoding="utf-8")
    assert load_answers(path) == unchecked
    failed = passport(FakeCar.android11(), answers=replace(ANSWERS, face_id_ok=False))
    assert failed.profile.write_blockers() == []
    assert any("Face ID" in item for item in failed.profile.broken_before())


def test_critical_answers_have_no_unchecked(tmp_path: Path) -> None:
    """READY и OTA: только да/нет; null в файле ответов — ошибка, а не «нет»."""
    path = tmp_path / "answers.json"
    data = json.loads(ANSWERS.to_json())
    data["ota_auto_update_off"] = None
    path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ValueError, match="ota_auto_update_off"):
        load_answers(path)
    replies = iter(["не проверить", "да", "не проверить", "нп", "нет", "?", "да", "да", ""])
    said: list[str] = []
    answers = ask_answers(lambda _q: next(replies), said.append, "оп")
    assert answers.ready is True
    assert (answers.seat_memory_ok, answers.face_id_ok, answers.keys_ok) == (None, None, False)
    assert answers.ota_auto_update_off is True
    assert answers.no_pending_update is True
    assert said.count("Ответьте «да» или «нет».") == 2, "READY и OTA без «не проверить»"


# --- разборщики на обоих форматах ---------------------------------------------------


def _dump(car: FakeCar, *args: str) -> str:
    return car(args).stdout


@pytest.mark.parametrize("make", PROFILES)
def test_display_parser_reads_both_formats(make: Callable[[], FakeCar]) -> None:
    car = make()
    details = parse_display_details(_dump(car, "dumpsys", "display"))
    assert [d.display_id for d in details] == [d.display_id for d in car.displays]
    assert all(d.density_dpi for d in details)
    assert details[0].physical


def test_vhal_parser_reads_android11_and_14() -> None:
    assert parse_vhal_value("CarPropertyValue{mPropertyId=0x11400400, mValue=4}") == "4"
    text14 = "Property:0x11400400, status: 0, floatValues: [], int32Values: [8], string: "
    assert parse_vhal_value(text14) == "8"
    assert parse_vhal_value("java.lang.SecurityException: requires permission") is None


def test_occupant_zones_and_audio() -> None:
    car = FakeCar.android14()
    zones = parse_occupant_displays(
        _dump(car, "dumpsys", "car_service", "--services", "CarOccupantZoneService")
    )
    assert zones == {0: "MAIN", 2: "INSTRUMENT_CLUSTER"}
    car.recording = ("com.gac.voice",)
    car.focus_owners = ("com.gac.media",)
    facts = parse_audio(_dump(car, "dumpsys", "audio"))
    assert facts.focus_owners == ("com.gac.media",)
    assert facts.recording_packages == ("com.gac.voice",)


def test_probe_shell_errors_are_codes_not_exceptions() -> None:
    def shell(args: Sequence[str]) -> CommandResult:
        if args[0] == "dumpsys":
            raise subprocess.TimeoutExpired(list(args), 60)
        return CommandResult(tuple(args), 1, "", "error: closed")

    probes = run_phase0(shell)
    assert {probe.returncode for probe in probes.values()} == {-1, 1}


@pytest.mark.parametrize(
    ("in_firmware", "version", "expected"),
    [
        (True, "", True),
        (False, "", False),
        (None, "", None),
        (None, "GTMC_AY5T_AVNT_S273_260828_16.08_R", True),
        (None, "GTMC_AY5T_AVNT_S273_260828_16.08", None),
    ],
)
def test_russian_in_stock_firmware(
    in_firmware: bool | None, version: str, expected: bool | None
) -> None:
    car = FakeCar.android14()
    car.stock_russian = in_firmware
    car.props["ro.build.display.id"] = version or "OTHER"
    caps = capabilities(run_phase0(car))
    assert caps.stock_russian is expected
    assert RUSSIAN_LINES[expected] in capability_lines(caps)
    assert car.writes() == [], "проверка только читает"


@pytest.mark.skipif(shutil.which("sh") is None, reason="нет sh")
@pytest.mark.parametrize(
    ("strings", "expected"),
    [
        ("设置\0Текущий язык\0", ["1", "1"]),
        ("设置\0当前语言\0", ["1", "0"]),
        ("", ["0", "0"]),
    ],
)
def test_russian_script_in_real_shell(strings: str, expected: list[str], tmp_path: Path) -> None:
    """Тот же текст, что уходит в машину, выполняет настоящий sh; pm и unzip подменены."""
    table = tmp_path / "resources.arsc"
    table.write_bytes(b"\x02\x00\n\x00" + strings.encode("utf-8"))
    stubs = (
        "pm() { echo package:/system/app/S/S.apk; }; "
        f"unzip() {{ [ \"$2\" = /system/app/S/S.apk ] && cat '{table.as_posix()}'; }}; "
    )
    assert STOCK_RUSSIAN_SCRIPT.isascii()
    done = subprocess.run(  # noqa: S603
        [str(shutil.which("sh")), "-c", stubs + STOCK_RUSSIAN_SCRIPT],
        capture_output=True,
        text=True,
        check=False,
    )
    assert done.stdout.split() == expected, done.stderr


def test_unread_formalities_do_not_stop_the_passport() -> None:
    """Серийная магнитола не отдала режим SELinux и dumpsys display: ответ есть в других пробах."""
    denied = {"getenforce": "Permission denied", "dumpsys display": "Permission denied"}
    built = passport(FakeCar.android11(fail=dict(denied)))
    assert built.profile.security.selinux.value == "Enforcing"
    center = built.profile.displays.center
    assert (center.width_px, center.height_px) == (2560, 1440)
    assert any("am get-config" in note for note in built.notes)
