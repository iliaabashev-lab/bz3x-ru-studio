"""Фаза 0 на настоящем выводе AAOS 14: образцы сняты кнопкой 2 с двойника в облаке."""

from __future__ import annotations

import dataclasses
import json
from pathlib import Path

import pytest

from bz3x_studio.car.survey import (
    FIVE_GIB,
    SURVEY_PROBES,
    ProbeOutput,
    SurveyFacts,
    Verdict,
    analyze,
    build_info_from_props,
    overall,
    parse_df_free_bytes,
    parse_getprop,
    parse_vhal_vin,
    render_report,
    run_probes,
    save_raw,
    verdicts,
    vin_verdict,
    write_survey,
)
from bz3x_studio.identity import mask_vin
from bz3x_studio.twin.runner import FORBIDDEN_SHELL_HEADS
from tests.conftest import VIN_A, VIN_B

DATA = Path(__file__).resolve().parents[1] / "data" / "aaos14_twin"


def _sample(name: str) -> str:
    return (DATA / f"{name}.txt").read_text(encoding="utf-8")


def _outputs() -> dict[str, ProbeOutput]:
    outputs: dict[str, ProbeOutput] = {}
    for name, command in SURVEY_PROBES.items():
        path = DATA / f"{name}.txt"
        stdout = path.read_text(encoding="utf-8") if path.is_file() else ""
        outputs[name] = ProbeOutput(name, " ".join(command), 0, stdout, "")
    return outputs


# Команды, которые только читают. Любая новая проба должна попасть сюда осознанно.
READ_ONLY = {
    ("getprop",),
    ("pm", "list"),
    ("am", "get-current-user"),
    ("dumpsys",),
    ("getenforce",),
    ("df",),
    ("service", "list"),
    ("settings", "list"),
    ("cmd", "overlay", "list"),
    ("cmd", "car_service", "get-property-value"),
}


def test_every_probe_only_reads() -> None:
    for name, command in SURVEY_PROBES.items():
        assert any(command[: len(prefix)] == prefix for prefix in READ_ONLY), name
        assert command[0] not in FORBIDDEN_SHELL_HEADS, name


def test_driver_packages_probe_added_after_current_user() -> None:
    calls: list[tuple[str, ...]] = []

    def shell(command: tuple[str, ...]) -> ProbeOutput:
        calls.append(command)
        stdout = "12\n" if command == ("am", "get-current-user") else ""
        return ProbeOutput(command[0], " ".join(command), 0, stdout, "")

    outputs = run_probes(shell)
    assert outputs["packages_driver"].command.endswith("--user 12")
    assert calls[-1] == ("pm", "list", "packages", "--show-versioncode", "--user", "12")

    calls.clear()
    outputs = run_probes(lambda c: ProbeOutput(c[0], " ".join(c), 0, "", ""))
    assert "packages_driver" not in outputs


def test_parsers_on_twin_output() -> None:
    props = parse_getprop(_sample("getprop"))
    assert props["ro.build.version.sdk"] == "34"
    assert props["ro.build.type"] == "userdebug"
    build = build_info_from_props(props)
    assert build.release == "14"
    assert build.sdk_int == 34
    assert build.fingerprint.endswith(":userdebug/dev-keys")
    # df в AAOS 14 показывает /data как /data/user/0.
    assert parse_df_free_bytes(_sample("data_free")) == 11725988 * 1024
    assert parse_df_free_bytes("") is None
    # Эмулятор отдаёт VIN с буквой I; на машине придёт VIN из 17 знаков.
    assert parse_vhal_vin(_sample("vhal_vin")) == "1GCARVIN123456789"
    assert parse_vhal_vin("Property:0x11100100, status: 1, string: ") is None
    assert parse_vhal_vin("SecurityException: requires android.car.permission.CAR_INFO") is None


def test_analyze_twin() -> None:
    facts = analyze(_outputs())
    assert facts.build is not None
    assert facts.build_error is None
    assert facts.automotive
    assert facts.headless_system_user
    assert facts.selinux == "Enforcing"
    assert facts.current_user == 12
    assert [u.user_id for u in facts.users] == [0, 10, 11, 12]
    assert facts.data_free_bytes is not None
    assert facts.data_free_bytes > FIVE_GIB
    assert [d.size for d in facts.displays if d.physical] == ["1920x1080", "528x792"]
    assert facts.packages_total > 200
    assert facts.packages_third_party == 0
    assert facts.vhal_vin == "1GCARVIN123456789"
    assert facts.serialno == "EMULATOR37X3X10X0"
    assert facts.warnings == ()


def test_analyze_survives_broken_output() -> None:
    outputs = {name: ProbeOutput(name, "x", 1, "", "error: closed") for name in SURVEY_PROBES}
    facts = analyze(outputs)
    assert facts.build is None
    assert facts.current_user is None
    assert facts.selinux == "не прочитан"
    assert len(facts.warnings) == 2


@pytest.mark.parametrize(
    ("vhal", "emulator", "level"),
    [
        (None, False, "ВНИМАНИЕ"),
        (VIN_A, False, "OK"),
        (VIN_B, False, "СТОП"),
        ("1GCARVIN123456789", True, "ВНИМАНИЕ"),
    ],
)
def test_vin_verdict(vhal: str | None, emulator: bool, level: str) -> None:
    assert vin_verdict(vhal, VIN_A, emulator=emulator).level == level


def _facts(**changes: object) -> SurveyFacts:
    import dataclasses

    return dataclasses.replace(analyze(_outputs()), **changes)  # type: ignore[arg-type]


def test_low_space_is_stop() -> None:
    items = verdicts(
        _facts(data_free_bytes=FIVE_GIB - 1),
        vin_item=Verdict("OK", "VIN совпал"),
        registry_items=[],
    )
    assert any(item.level == "СТОП" and "5 ГБ" in item.text for item in items)
    assert overall(items).startswith("СТОП")


def test_report_files(tmp_path: Path) -> None:
    facts = analyze(_outputs())
    items = verdicts(
        facts,
        vin_item=vin_verdict(facts.vhal_vin, VIN_A, emulator=True),
        registry_items=[Verdict("OK", "Это двойник: в реестр клиента ничего не записано.")],
    )
    screens = next(item.text for item in items if item.text.startswith("Экраны Android"))
    assert "физических 2 (1920×1080 160 dpi; 528×792 160 dpi)" in screens
    assert "виртуальных 2" in screens
    assert overall(items).startswith("Сведения собраны")
    directory = tmp_path / "phase0" / "20261206-000512Z"
    save_raw(_outputs(), directory)
    text = render_report(
        model="Twin AAOS 2025",
        registry_vin=VIN_A,
        serial="emulator-5556",
        items=items,
        directory=directory,
        stamp="20261206-000512Z",
    )
    report = write_survey(directory, facts=facts, items=items, report_text=text, registry_vin=VIN_A)
    assert report.read_bytes().startswith(b"\xef\xbb\xbf")
    report_text = report.read_text(encoding="utf-8-sig")
    assert "ничего не изменено" in report_text
    payload = json.loads((directory / "survey.json").read_text(encoding="utf-8"))
    # Решение 8: в файлах для разработчика только маска VIN.
    for vin in (VIN_A, "1GCARVIN123456789"):
        assert vin not in report_text
        assert vin not in json.dumps(payload, ensure_ascii=False)
    assert mask_vin(VIN_A) in report_text
    assert payload["vhal_vin_read"] is True
    assert (directory / "raw" / "getprop.txt").read_text(encoding="utf-8").startswith("$ getprop")


def test_report_shows_gtmc_firmware_version() -> None:
    """Отчёт кнопки 2 показывает прошивку GTMC: видно, стоит ли уже русская 16.08_R."""
    facts = analyze(_outputs())
    props = {**facts.props, "ro.vendor.gtmc.version": "GTMC_AY5T_AVNT_S273_260828_16.08_R"}
    items = verdicts(
        dataclasses.replace(facts, props=props), vin_item=Verdict("OK", "VIN"), registry_items=[]
    )
    assert Verdict("OK", "Прошивка магнитолы: GTMC_AY5T_AVNT_S273_260828_16.08_R.") in items
