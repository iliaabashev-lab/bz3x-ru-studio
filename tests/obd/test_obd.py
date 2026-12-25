"""Пакет obd: ISO-TP, профиль, адаптер, UDS с 0x78, коды, питание, импорт журналов."""

from __future__ import annotations

import json
import re
from collections.abc import Callable
from pathlib import Path

import pytest

from bz3x_studio.obd import power
from bz3x_studio.obd.dtc import Dtc, diff, dtc_code, parse_dtc_response
from bz3x_studio.obd.elm import BAUD_RATES, BusUnavailable, CableRejected, ElmAdapter
from bz3x_studio.obd.isotp import Frame, IsoTpError, assemble, parse_frames
from bz3x_studio.obd.log_importer import LogImportError, import_log, parse_log
from bz3x_studio.obd.profile import LoadedProfile, ObdProfile, ObdProfileError, load_profile
from bz3x_studio.obd.session import (
    CACHE_FILE,
    ObdSession,
    clear_dtcs,
    open_session,
    probe_report,
    read_cache,
    read_dtcs,
    read_mcu_serial,
    run_procedure,
)
from bz3x_studio.obd.transport import (
    ElmLink,
    NoSerialPorts,
    NvmWriteRefused,
    ObdError,
    ObdTimeout,
)
from bz3x_studio.obd.uds import PENDING_LIMIT_S, NegativeResponse, UdsClient
from tests.conftest import VIN_A
from tests.obd.fake_els27 import FakeELS27, HeadUnit, segment

PROFILE = load_profile()


def connect(
    fake: FakeELS27,
    tmp_path: Path | None = None,
    *,
    offset: float = 0.0,
    profile: LoadedProfile = PROFILE,
    journal: Callable[[dict[str, object]], None] | None = None,
) -> ObdSession:
    return open_session(
        "auto",
        profile,
        transport_factory=lambda _port: fake,
        port_lister=lambda: [fake.name],
        latency=lambda _port: None,
        cache_path=tmp_path / CACHE_FILE if tmp_path else None,
        voltage_offset=offset,
        sleep=fake.advance,
        monotonic=fake.clock,
        notify=lambda _text: None,
        journal=journal,
    )


# --- ISO-TP -------------------------------------------------------------------------------


def test_isotp_spaced_compact_banners_and_foreign_ids() -> None:
    frames = [segment(bytes.fromhex("62F190") + VIN_A.encode())]
    text = "\n".join(
        [
            "SEARCHING...",
            "7E8 03 41 05 7B AA AA AA AA",
            *[
                ("7AB" + frame.hex().upper()) if index % 2 else "7AB " + frame.hex(" ").upper()
                for index, frame in enumerate(frames[0])
            ],
            "OK",
        ]
    )
    parsed, no_data, errors = parse_frames(text, 0x7AB)
    assert not no_data
    assert not errors
    assert assemble(parsed) == [bytes.fromhex("62F190") + VIN_A.encode()]


def test_isotp_rejects_wrong_order_and_short_message() -> None:
    frames = [Frame(0x7AB, item) for item in segment(bytes(range(20)))]
    with pytest.raises(IsoTpError, match="вместо"):
        assemble([frames[0], frames[2], frames[1]])
    with pytest.raises(IsoTpError, match="оборвано"):
        assemble(frames[:-1])
    single = [Frame(0x7AB, bytes.fromhex("0254AAAAAAAAAAAA"))]
    assert assemble(single) == [b"\x54\xaa"[:2]]
    exact = [Frame(0x7AB, bytes.fromhex("0154AAAAAAAAAAAA"))]
    assert assemble(exact) == [b"\x54"], "длина берётся из PCI, набивка отбрасывается"


def test_isotp_errors_and_no_data() -> None:
    _frames, no_data, _errors = parse_frames("NO DATA", 0x7AB)
    assert no_data
    _frames, _no_data, errors = parse_frames("CAN ERROR", 0x7AB)
    assert errors == ["CAN ERROR"]


# --- профиль ------------------------------------------------------------------------------


def test_profile_is_strict_and_hashed(tmp_path: Path) -> None:
    assert len(PROFILE.sha256) == 64
    assert PROFILE.profile.head_unit.tx_id == "72B"
    assert PROFILE.profile.buses["ms_can"].pins == (3, 11)
    data = json.loads(PROFILE.profile.model_dump_json())
    data["operations"]["routine_usb"]["confirmed"] = False
    path = tmp_path / "p.json"
    path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ObdProfileError, match="не подтверждена"):
        load_profile(path)
    data["operations"]["routine_usb"]["confirmed"] = True
    data["extra"] = 1
    path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ObdProfileError):
        load_profile(path)


# --- адаптер ------------------------------------------------------------------------------


@pytest.mark.parametrize("baud", BAUD_RATES)
def test_adapter_found_on_any_baud(baud: int) -> None:
    fake = FakeELS27(baud=baud)
    adapter = ElmAdapter(fake, monotonic=fake.clock, sleep=fake.advance)
    info = adapter.open()
    assert info.baud == baud
    assert info.is_stn
    assert fake.commands.count("ATZ") == 1
    assert {"ATE0", "ATL0", "ATS0", "ATH1", "ATAL", "ATCAF1", "ATAT1"} <= set(fake.commands)


class FakeChip(FakeELS27):
    """Драйвер FTDI узнал подделку: на любую запись приходит его строка, адаптер молчит."""

    def write(self, data: bytes) -> None:
        self._out += b"NON GENUINE DEVICE FOUND!"


def test_counterfeit_ftdi_is_named() -> None:
    with pytest.raises(ObdError, match="поддельный"):
        connect(FakeChip())


def test_no_ports_is_a_separate_error() -> None:
    with pytest.raises(NoSerialPorts, match="нет USB-COM портов"):
        open_session(
            "auto",
            PROFILE,
            transport_factory=lambda _port: FakeELS27(),
            port_lister=list,
            latency=lambda _port: None,
            cache_path=None,
        )


def test_elm_without_stn_has_no_ms_can() -> None:
    fake = FakeELS27(stn=False)
    adapter = ElmAdapter(fake, monotonic=fake.clock)
    assert not adapter.open().is_stn
    profile = PROFILE.profile
    with pytest.raises(BusUnavailable, match="STN"):
        adapter.select_bus("ms_can", profile.buses["ms_can"], profile.head_unit)


def test_one_lost_answer_gets_second_pass() -> None:
    """Разовая помеха в первом проходе: решает второй, чистый."""
    fake = FakeELS27(lose_atrv=frozenset({17}))
    adapter = ElmAdapter(fake, monotonic=fake.clock)
    adapter.open()
    assert adapter.attest().lost == 0


def test_cable_attestation_rejects_repeated_loss() -> None:
    fake = FakeELS27(lose_atrv=frozenset({17, 57}))
    adapter = ElmAdapter(fake, monotonic=fake.clock)
    adapter.open()
    with pytest.raises(CableRejected, match="1 из 40"):
        adapter.attest()


def test_nvm_writes_refused() -> None:
    fake = FakeELS27()
    link = ElmLink(fake, monotonic=fake.clock)
    for command in ("ATPP 0C SV 23", "STSBR 2000000", "stsave"):
        with pytest.raises(NvmWriteRefused):
            link.command(command)
    assert not fake.commands


# --- сессия -------------------------------------------------------------------------------


def test_session_hs_can_reads_vin_serial_dtc(tmp_path: Path) -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A), banner_once=True, foreign_frame=True)
    session = connect(fake, tmp_path)
    assert session.bus == "hs_can"
    assert session.vin == VIN_A
    assert session.voltage.zone == "green"
    assert session.attestation.lost == 0
    assert read_mcu_serial(session) == "MCU2026A0001234567890"
    codes = read_dtcs(session)
    assert [item.code for item in codes] == ["B1A11-55", "U0146-87"]
    assert "сеть обмена данными" in codes[1].description
    assert "STCFCPA72B,7AB" in fake.commands
    assert "ATCRA7AB" in fake.commands
    cache = read_cache(tmp_path / CACHE_FILE)
    assert cache["port"] == "COM7"
    assert cache["bus"] == "hs_can"
    report = probe_report(session, mcu_serial="x", dtc_before=codes)
    text = json.dumps(report, ensure_ascii=False)
    assert VIN_A not in text
    assert VIN_A.encode().hex().upper() not in text
    assert "ответ с VIN скрыт" in text
    assert not fake.violations


def test_session_falls_back_to_ms_can_on_stn() -> None:
    fake = FakeELS27(HeadUnit(bus="ms_can", vin=VIN_A))
    session = connect(fake)
    assert session.bus == "ms_can"
    assert session.vin == VIN_A
    assert "STP53" in fake.commands
    assert "STPBR500000" in fake.commands
    # Регрессия аудита: фильтры HS-CAN чистятся до адресов MS-CAN («шина → фильтры»).
    tail = fake.commands[len(fake.commands) - fake.commands[::-1].index("STPBR500000") :]
    assert tail.index("STFAC") < tail.index("ATCRA7AB")
    # Сначала молча слушать (ATCSM1 → STMA), потом адреса и первая передача.
    assert tail.index("ATCSM1") < tail.index("STMA") < tail.index("ATSH72B")
    assert not fake.violations


def test_silent_ms_can_gets_no_transmission() -> None:
    """На контактах 3 и 11 нет кадров: оба круга поиска только слушают, запросов туда нет."""
    fake = FakeELS27(HeadUnit(bus="ms_can", vin=VIN_A), ms_can_traffic=False)
    with pytest.raises(ObdError, match="ни одного кадра ни на одной скорости"):
        connect(fake)
    assert not fake.violations, "ни одного кадра на MS-CAN без прослушивания"
    first = fake.commands.index("STP53")
    again = fake.commands.index("ATSH72B", first)
    assert [c for c in fake.commands[first:again] if c.startswith("STPBR")] == [
        "STPBR500000",
        "STPBR250000",
        "STPBR125000",
    ]
    assert "ATSH72B" not in fake.commands[fake.commands.index("STP53", again) :]


def test_ms_can_on_125k_is_found_by_listening() -> None:
    """Как bz3x-tool из legacy_ref: MS-CAN на 500, 250 и 125 кбит/с, передача только на живой."""
    fake = FakeELS27(HeadUnit(bus="ms_can", vin=VIN_A), ms_can_baud=125000)
    session = connect(fake)
    assert session.bus == "ms_can"
    assert session.vin == VIN_A
    assert not fake.violations, "на 500 и 250 кбит/с ни одного кадра не передано"
    tail = fake.commands[fake.commands.index("STP53") :]
    assert tail.index("STPBR125000") < tail.index("ATSH72B")


def test_session_ms_can_unit_with_plain_elm_is_unreachable() -> None:
    fake = FakeELS27(HeadUnit(bus="ms_can"), stn=False)
    with pytest.raises(ObdError, match="ни на одной шине"):
        connect(fake)


def test_red_voltage_stops_before_bus() -> None:
    fake = FakeELS27(voltage=11.9)
    session = connect(fake, offset=0.4)
    assert session.voltage.zone == "red", "поправка не обходит порог 12,0 В"
    assert session.vin is None
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == "error"
    assert "заблокирована" in result.message


def test_prepare_usb_service_ok() -> None:
    enabled: list[bool] = []
    unit = HeadUnit(vin=VIN_A, on_usb=lambda: enabled.append(True))
    fake = FakeELS27(unit)
    session = connect(fake)
    dry = run_procedure(session, "prepare_usb_service", dry_run=True)
    assert dry.outcome == "dry_run"
    assert not enabled
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == "ok", result.message
    assert enabled == [True]
    assert fake.procedure_state == [("3101AE65", 0, "FF")]
    assert fake.at == 1
    assert fake.st == "32", "ATAT1 и ATST32 вернулись в finally"
    assert [step["request"] for step in result.steps] == ["1003", "3101AE65"]


@pytest.mark.parametrize(
    ("nrc", "outcome", "fallback"),
    [(0x33, "refused", True), (0x22, "conditions", False), (0x31, "unsupported", True)],
)
def test_prepare_usb_refusal_without_retries(nrc: int, outcome: str, fallback: bool) -> None:
    fake = FakeELS27(HeadUnit(refuse={"3101AE65": nrc}))
    session = connect(fake)
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == outcome
    assert (result.fallback is not None) is fallback
    assert fake.commands.count("3101AE65") == 1, "ни одного повтора"
    after = fake.commands[fake.commands.index("3101AE65") :]
    assert after == ["3101AE65", "ATAT1", "ATST32", "1001"], "в finally ATAT1 и ATST32, затем 1001"
    if nrc == 0x22:
        assert "READY" in result.message


def test_hard_reset_waits() -> None:
    fake = FakeELS27()
    session = connect(fake)
    start = fake.now
    result = run_procedure(session, "ecu_hard_reset", dry_run=False, sleep=fake.advance)
    assert result.outcome == "ok"
    assert fake.unit.resets == 1
    assert fake.now - start >= 25


# --- журнал, обрывы и закрытие порта -------------------------------------------------------


def test_every_exchange_is_logged_with_time_and_without_vin() -> None:
    lines: list[dict[str, object]] = []
    fake = FakeELS27(HeadUnit(vin=VIN_A, pending={"22F190": (2, "prompt")}))
    session = connect(fake, journal=lines.append)
    sent = [str(line["tx"]) for line in lines if line["tx"]]
    assert sent[0] == "ATI"
    assert sent[1] == "ATZ"
    assert "22F190" in sent
    assert all(re.fullmatch(r"[\d-]{10}T[\d:.]{12}\+00:00", str(line["at"])) for line in lines)
    assert all(line["port"] == "COM7" and isinstance(line["ms"], int) for line in lines)
    text = json.dumps([lines, probe_report(session)], ensure_ascii=False).upper()
    for piece in (VIN_A, VIN_A.encode().hex().upper(), VIN_A[3:10].encode().hex().upper()):
        assert piece not in text, "VIN скрыт и в мониторе после 0x78, и при ручном FC"
    assert "ОТВЕТ С VIN СКРЫТ" in text


def test_timeout_is_logged_with_what_arrived() -> None:
    lines: list[dict[str, object]] = []
    fake = FakeELS27(baud=38400)
    connect(fake, journal=lines.append)
    first = lines[0]
    assert first["tx"] == "ATI"
    assert "не ответил за 1.0 с" in str(first["error"])
    assert first["rx"], "мусор чужой скорости виден в журнале"


def test_full_disk_does_not_break_the_procedure() -> None:
    def full(_item: dict[str, object]) -> None:
        raise OSError(28, "No space left on device")

    fake = FakeELS27()
    session = connect(fake, journal=full)
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == "ok"


class ForeignPort(FakeELS27):
    """Чужой USB-COM: печатает своё и никогда не отвечает «>»."""

    def write(self, data: bytes) -> None:
        self._out += b"$GPRMC,120000,V*3A\r\n"


def test_auto_skips_busy_and_foreign_ports_and_closes_them() -> None:
    foreign, good = ForeignPort(name="COM4"), FakeELS27(HeadUnit(vin=VIN_A), name="COM7")
    lines: list[dict[str, object]] = []

    def factory(port: str) -> FakeELS27:
        if port == "COM3":
            raise ObdError("порт COM3 не открылся: PermissionError(13)")
        return foreign if port == "COM4" else good

    session = open_session(
        "auto",
        PROFILE,
        transport_factory=factory,
        port_lister=lambda: ["COM3", "COM4", "COM7"],
        latency=lambda _port: None,
        cache_path=None,
        sleep=good.advance,
        monotonic=lambda: foreign.now + good.now,
        notify=lambda _text: None,
        journal=lines.append,
    )
    assert session.info.port == "COM7"
    assert foreign.closed, "чужой порт отпущен"
    assert foreign.now < 10, "на чужом порту не дольше пяти рукопожатий"
    assert not good.closed
    assert "COM3" in str(lines[0]["error"])
    session.close()
    assert good.closed


class Interrupted(FakeELS27):
    """Ctrl+C посреди обмена."""

    def __init__(self, on: str) -> None:
        super().__init__()
        self.on = on

    def write(self, data: bytes) -> None:
        if data.startswith(self.on.encode()):
            raise KeyboardInterrupt
        super().write(data)


@pytest.mark.parametrize("command", ["ATE0", "ATRV", "22F190"])
def test_port_is_released_on_ctrl_c(command: str) -> None:
    fake = Interrupted(command)
    with pytest.raises(KeyboardInterrupt):
        connect(fake)
    assert fake.closed


def test_late_answer_is_not_taken_for_the_next_command() -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    session = connect(fake)
    link = session.adapter.link
    fake.lose_atrv = frozenset({fake.atrv_count + 1})
    with pytest.raises(ObdTimeout):
        link.command("ATRV")
    fake._out += b"13.8V\r\r>"  # ответ всё-таки пришёл, но позже срока
    assert read_mcu_serial(session) == fake.unit.mcu_serial


class DiesAfterRefusal(FakeELS27):
    """Адаптер зависает сразу после отказа ГУ в служебной процедуре."""

    def _at(self, cmd: str) -> None:
        if cmd == "AT1" and "3101AE65" in self.commands:
            return
        super()._at(cmd)


def test_adapter_failure_does_not_hide_security_refusal() -> None:
    """Иначе отказ доступа выглядел бы сбоем связи и процедура ушла бы повторно."""
    fake = DiesAfterRefusal(HeadUnit(refuse={"3101AE65": 0x36}))
    session = connect(fake)
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == "refused"
    assert fake.commands.count("3101AE65") == 1
    assert any("ATAT1" in step["request"] for step in result.steps), "сбой записан в шаги"


def test_steps_are_sent_exactly_as_in_profile() -> None:
    base = PROFILE.profile
    reset = base.procedures["ecu_hard_reset"].model_copy(
        update={"steps": ("session_extended", "read_mcu_serial", "ecu_reset")}
    )
    changed = base.model_copy(update={"procedures": {**base.procedures, "ecu_hard_reset": reset}})
    fake = FakeELS27()
    session = connect(fake, profile=LoadedProfile(changed, PROFILE.sha256, "test"))
    before = len(fake.commands)
    dry = run_procedure(session, "ecu_hard_reset", dry_run=True)
    result = run_procedure(session, "ecu_hard_reset", dry_run=False, sleep=fake.advance)
    assert result.outcome == "ok"
    assert fake.commands[before:] == ["1003", "22F18C", "1101"]
    assert dry.message == "сухой прогон: 1003 → 22F18C → 1101"


# --- 0x78 ---------------------------------------------------------------------------------


@pytest.mark.parametrize("stn", [True, False])
def test_pending_inline(stn: bool) -> None:
    fake = FakeELS27(HeadUnit(pending={"3101AE65": (3, "inline")}), stn=stn)
    session = connect(fake)
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == "ok"
    assert not fake.violations


@pytest.mark.parametrize("stn", [True, False])
def test_pending_prompt_uses_filtered_monitor(stn: bool) -> None:
    fake = FakeELS27(HeadUnit(pending={"3101AE65": (4, "prompt")}), stn=stn)
    session = connect(fake)
    result = run_procedure(session, "prepare_usb_service", dry_run=False, sleep=fake.advance)
    assert result.outcome == "ok", result.message
    assert not fake.violations, fake.violations
    assert not fake.monitoring
    if stn:
        # Первый STFAC теперь даёт настройка шины («шина → фильтры»); монитор свой.
        start = fake.commands.index("STFPA7AB,7FF") - 1
        assert fake.commands[start : start + 3] == ["STFAC", "STFPA7AB,7FF", "STM"]
        assert fake.filters == [], "фильтры очищены в finally"
    else:
        assert "ATMA" in fake.commands
    exchange = session.client.history[-1]
    assert exchange.monitored
    assert exchange.pending == 4


def test_pending_prompt_long_answer_needs_manual_flow_control() -> None:
    fake = FakeELS27(HeadUnit(vin=VIN_A))
    session = connect(fake)
    fake.unit.pending["22F190"] = (2, "prompt")
    payload = session.client.request("22F190")
    assert payload.startswith(bytes.fromhex("62F190") + VIN_A.encode())
    at = fake.commands.index("3000000000000000")
    assert fake.commands[at - 1] == "ATCAF0"
    assert fake.commands[at + 1] == "ATCAF1"
    assert not fake.violations


def test_pending_gives_up_after_limit() -> None:
    fake = FakeELS27()
    session = connect(fake)
    fake.unit.pending["22F18C"] = (500, "prompt")
    start = fake.now
    with pytest.raises(ObdTimeout, match="0x78"):
        session.client.request("22F18C")
    assert fake.now - start <= PENDING_LIMIT_S + 2
    assert not fake.monitoring


def test_negative_response_carries_bus() -> None:
    fake = FakeELS27()
    session = connect(fake)
    with pytest.raises(NegativeResponse) as caught:
        session.client.request("2EF190AA")
    assert caught.value.unsupported
    assert caught.value.bus == "hs_can"


def test_clear_dtc() -> None:
    fake = FakeELS27()
    session = connect(fake)
    clear_dtcs(session)
    assert read_dtcs(session) == ()


def test_uds_client_is_locked_while_waiting() -> None:
    fake = FakeELS27()
    session = connect(fake)
    client: UdsClient = session.client
    assert client.lock.acquire(blocking=False)
    client.lock.release()


# --- коды неисправностей ------------------------------------------------------------------


def test_dtc_decoder_and_diff() -> None:
    assert dtc_code(0x01, 0x23, 0x00) == "P0123-00"
    assert dtc_code(0xC1, 0x46, 0x87) == "U0146-87"
    assert dtc_code(0x9A, 0x11, 0x55) == "B1A11-55"
    assert dtc_code(0x40, 0x35, 0x01) == "C0035-01"
    with pytest.raises(ObdError):
        parse_dtc_response(bytes.fromhex("5902FF0102"))
    before = (Dtc("U0146-87", 9), Dtc("B1A11-55", 8))
    after = (Dtc("U0146-87", 8), Dtc("P0123-00", 1))
    change = diff(before, after)
    assert [item.code for item in change.appeared] == ["P0123-00"]
    assert [item.code for item in change.disappeared] == ["B1A11-55"]
    assert [item.code for item in change.kept] == ["U0146-87"]
    assert diff((), ()).lines() == ["кодов неисправностей нет ни до, ни после"]


# --- питание ------------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("raw", "offset", "zone"),
    [
        (13.8, 0.0, "green"),
        (12.6, 0.0, "green"),
        (12.55, 0.0, "yellow"),
        (12.55, 0.1, "green"),
        (11.95, 0.5, "red"),
        (15.1, 0.0, "yellow"),
        (15.3, 0.0, "red"),
    ],
)
def test_voltage_zones(raw: float, offset: float, zone: str) -> None:
    assert power.classify_voltage(raw, offset).zone == zone


def test_voltage_offset_limit() -> None:
    with pytest.raises(ObdError, match=r"±0\.5"):
        power.classify_voltage(13.0, 0.6)


def test_laptop_power_rules(tmp_path: Path) -> None:
    assert power.LaptopPower(49, False).write_allowed is False
    assert power.LaptopPower(50, False).write_allowed is True
    assert power.LaptopPower(10, True).write_allowed is True
    battery = tmp_path / "BAT0"
    battery.mkdir()
    (battery / "type").write_text("Battery", encoding="ascii")
    (battery / "capacity").write_text("63", encoding="ascii")
    mains = tmp_path / "AC"
    mains.mkdir()
    (mains / "type").write_text("Mains", encoding="ascii")
    (mains / "online").write_text("0", encoding="ascii")
    assert power._linux_power(tmp_path) == power.LaptopPower(63, False)
    with power.keep_awake() as _held:
        pass


def test_keep_awake_release_clears_continuous_request() -> None:
    """Регрессия аудита: прежнее состояние без ES_CONTINUOUS не снимало запрет сна."""
    assert power.restore_state(0) == power.ES_CONTINUOUS
    assert power.restore_state(power.ES_SYSTEM_REQUIRED) == power.ES_CONTINUOUS
    assert power.restore_state(-2147483648) == power.ES_CONTINUOUS, "знаковое чтение DWORD"
    held = power.ES_CONTINUOUS | power.ES_DISPLAY_REQUIRED
    assert power.restore_state(held) == held, "чужой постоянный запрет возвращается"


# --- импорт журнала -----------------------------------------------------------------------


def _vin_frames(can_id: str, vin: str) -> list[str]:
    return [
        f"{can_id} " + frame.hex(" ").upper()
        for frame in segment(bytes.fromhex("62F190") + vin.encode())
    ]


def test_import_log_confirms_operations_and_ids() -> None:
    text = "\n".join(
        [
            "12:00:01.100 > ATSH 72B",
            "12:00:01.200 > ATSP6",
            "TX: 22F190",
            *[f"RX: {line}" for line in _vin_frames("7AB", VIN_A)],
            "> 1003",
            "7AB 06 50 03 00 1E 01 F4 AA",
            "> 3101AE65",
            "7AB037F3178AAAAAAAA",
            "7AB0571 01 AE 65 00 AA AA".replace(" ", ""),
            "> 22F1A0",
            "7AB 03 7F 22 31 AA AA AA AA",
        ]
    )
    result = import_log(text, PROFILE.profile)
    assert result.head_unit.tx_id == "72B"
    assert result.head_unit.rx_id == "7AB"
    assert result.confirmed == {"read_vin": 1, "routine_usb": 1, "session_extended": 1}
    assert result.unknown == ["строка 12: 22F1A0 → 7F2231"]
    assert result.profile is not None
    assert result.profile.bus_order[0] == "hs_can"


def test_import_log_takes_ids_from_log() -> None:
    text = "\n".join(["ATSH 726", "STP 53", "22F190", *_vin_frames("7A6", VIN_A)])
    result = import_log(text, PROFILE.profile)
    assert (result.head_unit.tx_id, result.head_unit.rx_id) == ("726", "7A6")
    assert result.profile is not None
    assert result.profile.bus_order == ("ms_can", "hs_can")
    ObdProfile.model_validate(result.profile.model_dump())


def test_import_log_needs_vin_answer() -> None:
    with pytest.raises(LogImportError, match="VIN"):
        import_log("1003\n7AB 06 50 03 00 1E 01 F4 AA\n", PROFILE.profile)
    events = parse_log("722 03 22 F1 90 00 00 00 00\n")
    assert events[0].can_id == 0x722, "идентификатор из цифр не принимается за время"
