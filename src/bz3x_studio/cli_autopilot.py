"""Автопилот ELS27: одна кнопка от адаптера в разъёме OBD до закрытого визита.

Порядок:
1. ноутбук: заряд от 50 % или сеть, запрет сна на всё время; каталог и список скрытия;
2. ELS27: порт, скорость, STN, кабель 40 запросами, ATRV и зона, шина HS-CAN → MS-CAN;
3. ГУ: VIN (22F190), серийник MCU (22F18C), снимок кодов (1902FF);
4. adb: по Wi-Fi (--adb-address) или USB-отладка служебной процедурой ГУ
   (1003 → ATAT0 + ATSTFF → 3101AE65). Отказ доступа: без повторов, 1001, отчёт
   obd_probe_report.json и два запасных пути (Wi-Fi или флешка 0-ФЛЕШКА);
5. ожидание adb до --wait секунд с подсказками по состоянию и драйверу, привязка к
   серийнику adb этой машины, тест кабеля 1 МБ: push → pull → SHA-256;
6. визит кнопки 3 (Фаза 0, аудит, FACTORY_ORIGINAL, модули, перезагрузка, 5 проверок,
   автооткат), с ATRV вместо мультиметра и жёсткой остановкой при VIN CAN ≠ VIN Android;
7. коды «до/после», стирание 14FFFFFF только с --clear-dtc, по --hard-reset перезапуск ГУ.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import subprocess
import tempfile
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Protocol, runtime_checkable

from bz3x_studio import cli as base
from bz3x_studio import cli_obd, cli_visit
from bz3x_studio.apps.catalog import CatalogError, load_catalog
from bz3x_studio.bundle import find_bundle
from bz3x_studio.car.connect import CAR_ADB_PORT, CarLink
from bz3x_studio.car.phase0 import Probe, capabilities
from bz3x_studio.identity import mask_vin
from bz3x_studio.introspector.profile_builder import CYRILLIC_IME_PACKAGES
from bz3x_studio.localization.center import hide_protected
from bz3x_studio.obd import power
from bz3x_studio.obd.dtc import Dtc, diff
from bz3x_studio.obd.session import (
    ObdSession,
    ProcedureResult,
    clear_dtcs,
    probe_report,
    read_dtcs,
    run_procedure,
    write_probe_report,
)
from bz3x_studio.obd.transport import ObdError
from bz3x_studio.orchestrator.actions import (
    TMP_DIR,
    ActionError,
    Device,
    push_checked,
    run_checked,
)
from bz3x_studio.registry import Vehicle
from bz3x_studio.twin.runner import CommandResult

DEFAULT_MODEL = "Toyota bZ3X"
CABLE_TEST_BYTES = 1024**2
CABLE_TEST_REMOTE = f"{TMP_DIR}/cable-test.bin"


@runtime_checkable
class Pullable(Protocol):
    def pull(self, remote: str, local: Path, timeout_s: float) -> CommandResult: ...


def _adb_visible(args: argparse.Namespace) -> bool:
    """Машина уже видна по adb (отладка включена раньше): служебная процедура не нужна."""
    link = CarLink(base._bundle_adb(), port=args.adb_port, notify=lambda _text: None)
    link.start()
    try:
        return any(item.state == "device" and not item.is_emulator for item in link.devices())
    finally:
        link.stop()


ADB_VISIBLE: Callable[[argparse.Namespace], bool] = _adb_visible


def preflight(args: argparse.Namespace) -> list[str]:
    """Предупреждения до работы: каталог (навигатор, музыка, клавиатура) и список скрытия."""
    warnings: list[str] = []
    repo = cli_visit._repo(args)
    try:
        catalog = load_catalog(repo)
    except CatalogError as exc:
        return [f"каталог приложений не читается: {exc}"]
    warnings += cli_visit.asset_check(repo, catalog)[0]
    if not any(app.package in CYRILLIC_IME_PACKAGES for app in catalog.apps):
        warnings.append(
            "В каталоге нет клавиатуры с кириллицей: если на машине её нет, ввод по-русски "
            "будет недоступен (аудит Фазы 0 покажет, что стоит на машине)."
        )
    names = find_bundle().hide_list()
    if not names:
        warnings.append(
            "config/hide-packages.txt пуст или его нет: модуль 1 ничего не скроет у водителя."
        )
    protected = [name for name in names if hide_protected(name)]
    if protected:
        warnings.append(
            "Из списка скрытия исключены системные пакеты (их скрытие ломает машину): "
            + ", ".join(protected)
        )
    return warnings


def _vehicle_for(vin: str) -> tuple[Vehicle, bool]:
    """Машина по VIN из CAN; новой записи реестра даётся модель профиля ELS27."""
    with base._open_registry() as registry:
        for vehicle in registry.list_vehicles():
            if vehicle.vin == vin:
                return vehicle, False
        return registry.register_vehicle(vin, model_name=DEFAULT_MODEL), True


def cable_test(device: Device) -> str:
    """1 МБ случайных байт: push → pull → SHA-256. Временный файл убирается в finally."""
    if not isinstance(device, Pullable):
        raise ActionError("канал не умеет забирать файлы (pull): тест кабеля невозможен")
    data = os.urandom(CABLE_TEST_BYTES)
    expected = hashlib.sha256(data).hexdigest()
    with tempfile.TemporaryDirectory(prefix="bz3x-cable-") as folder:
        local = Path(folder) / "cable-test.bin"
        local.write_bytes(data)
        back = Path(folder) / "back"
        back.mkdir()
        failed = True
        try:
            run_checked(device, "mkdir", "-p", TMP_DIR)
            push_checked(device, local, CABLE_TEST_REMOTE)
            try:
                result = device.pull(CABLE_TEST_REMOTE, back, 120.0)
            except subprocess.TimeoutExpired as exc:
                raise ActionError(f"тест кабеля: pull не ответил за {exc.timeout:.0f} с") from exc
            if result.returncode != 0:
                raise ActionError(f"тест кабеля: pull: {result.stderr.strip() or result.stdout}")
            got = back / "cable-test.bin"
            actual = hashlib.sha256(got.read_bytes()).hexdigest() if got.is_file() else "нет файла"
            failed = False
        finally:
            try:
                run_checked(device, "rm", "-f", CABLE_TEST_REMOTE)
            except ActionError:
                # Сбой уборки виден, если тест прошёл; при сбое теста главная причина та.
                if not failed:
                    raise
    if actual != expected:
        raise ActionError(
            "тест кабеля: 1 МБ вернулся с другой суммой SHA-256. Замените кабель USB или "
            "порт ноутбука: при записи такой кабель портит файлы."
        )
    return "Кабель USB: 1 МБ туда и обратно, SHA-256 совпала."


@dataclass
class AutopilotHooks:
    args: argparse.Namespace
    session: ObdSession
    vin: str
    mcu_serial: str | None
    dtc_before: tuple[Dtc, ...] | None
    warnings: list[str]
    usb_procedure: ProcedureResult | None
    bound_serial: str | None
    lines: list[str] = field(default_factory=list)

    def on_connected(self, context: cli_visit._Context) -> str | None:
        if self.bound_serial:
            self.lines.append(f"adb: ГУ {context.serial}, серийник из реестра этой машины.")
        else:
            self.lines.append(
                f"adb: ГУ {context.serial}; серийник впервые запишется за машиной после Фазы 0."
            )
        try:
            self.lines.append(cable_test(context.device))
        except ActionError as exc:
            return str(exc)
        return None

    def check_vin(self, probes: dict[str, Probe], context: cli_visit._Context) -> str | None:
        props = capabilities(probes).props
        android = {
            "VHAL": base._vhal_vin(probes),
            "persist.sys.vehicle.vin": props.get("persist.sys.vehicle.vin", "").strip().upper()
            or None,
        }
        known = {source: value for source, value in android.items() if value}
        for source, value in known.items():
            if value != self.vin:
                return (
                    f"VIN по CAN ({mask_vin(self.vin)}) не совпал с VIN Android из {source} "
                    f"({mask_vin(value) if len(value) == 17 else value}). Адаптер и кабель USB "
                    "подключены к разным машинам или ГУ переставлено: работа остановлена."
                )
        if known:
            self.lines.append(
                f"VIN по CAN совпал с Android ({', '.join(known)}): {mask_vin(self.vin)}."
            )
        else:
            context.report.warnings.append(
                "Android не сообщил VIN: сверка с VIN по CAN не выполнена."
            )
        return None

    def after_visit(self, context: cli_visit._Context) -> None:
        report = context.report
        session = self.session
        after: tuple[Dtc, ...] | None = None
        cleared = False
        reset: ProcedureResult | None = None
        try:
            after = read_dtcs(session)
        except ObdError as exc:
            self.warnings.append(f"коды после визита не прочитаны: {exc}")
        if after and self.args.clear_dtc and not self.args.dry_run:
            try:
                clear_dtcs(session)
                after = read_dtcs(session)
                cleared = True
            except ObdError as exc:
                self.warnings.append(f"коды не стёрты: {exc}")
        if self.args.hard_reset and not self.args.dry_run:
            reset = run_procedure(
                session, "ecu_hard_reset", dry_run=False, sleep=base.SLEEP, notify=base._print
            )
        directory = report.directory or context.directory
        data = probe_report(
            session,
            mcu_serial=self.mcu_serial,
            dtc_before=self.dtc_before or (),
            procedure=self.usb_procedure,
        )
        data["dtc_after"] = [item.description for item in after or ()]
        data["dtc_cleared"] = cleared
        data["hard_reset"] = reset.to_json() if reset else None
        path = write_probe_report(directory, data)
        info = session.info
        lines = [
            f"Адаптер {info.identity}"
            + (f" ({info.stn_identity})" if info.is_stn else "")
            + f", {info.port}, {info.baud} бод.",
            session.voltage.text(),
            f"Шина: {session.loaded.profile.buses[session.bus].title}.",
            *self.lines,
        ]
        if self.mcu_serial:
            lines.append(f"Серийник MCU ГУ: {self.mcu_serial}.")
        if self.usb_procedure is not None:
            lines.append(f"USB-отладка: {self.usb_procedure.message}.")
        if self.dtc_before is not None and after is not None:
            lines += [f"Коды ГУ: {line}" for line in diff(self.dtc_before, after).lines()]
        if cleared:
            lines.append("Коды ГУ стёрты (14FFFFFF) по ключу --clear-dtc.")
        elif after:
            lines.append("Коды не стирались: стирание только с ключом --clear-dtc.")
        if reset is not None:
            lines.append(f"Перезапуск ГУ по CAN: {reset.message}.")
        lines.append(f"Файл: {path.name} в папке отчёта.")
        report.sections.insert(0, ("Диагностика ELS27", lines))
        report.warnings += self.warnings


def _stop(session: ObdSession, parent: Path, text: str, *, code: int = 2, **extra: object) -> int:
    data = probe_report(session)
    data.update(extra)
    path = write_probe_report(cli_obd.stamp_dir(parent), data)
    base._print(text)
    base._print(f"Отчёт: {path}")
    return code


def cmd_autopilot(args: argparse.Namespace) -> int:
    laptop = cli_obd.LAPTOP()
    base._print(laptop.text().capitalize() + ".")
    if not args.dry_run and not laptop.write_allowed:
        raise base.CliError(
            f"Заряд ноутбука ниже {power.MIN_LAPTOP_PERCENT} % без сети: подключите зарядку. "
            "Разряд посреди записи оставит машину на полпути."
        )
    warnings = preflight(args)
    for line in warnings:
        base._print(f"ВНИМАНИЕ: {line}")
    with power.keep_awake():
        session = cli_obd.open_obd(args.obd_port, args.voltage_offset, base._layout())
        try:
            return _autopilot(args, session, warnings)
        finally:
            session.close()


def _autopilot(args: argparse.Namespace, session: ObdSession, warnings: list[str]) -> int:
    layout = base._layout()
    cli_obd.print_session(session)
    if session.voltage.zone == "red" or session.vin is None:
        return _stop(session, layout.root / "obd", session.voltage.text())
    vin = session.vin
    serial, codes, problems = cli_obd.read_snapshot(session)
    warnings += session.warnings + problems
    vehicle, added = _vehicle_for(vin)
    if added:
        base._print(f"Машина {mask_vin(vin)} добавлена в реестр как {DEFAULT_MODEL}.")
    vehicle_obd = layout.vehicle_dir(vehicle.vehicle_key) / "obd"
    procedure: ProcedureResult | None = None
    args.address = args.adb_address
    if not args.adb_address and not ADB_VISIBLE(args):
        if args.dry_run:
            dry = run_procedure(session, "prepare_usb_service", dry_run=True)
            return _stop(
                session,
                vehicle_obd,
                f"Сухой прогон: USB-отладка не включалась ({dry.message}). Машина не видна по "
                "adb, дальше без записи в ГУ не пройти.",
                code=0,
            )
        if not session.voltage.write_allowed:
            return _stop(session, vehicle_obd, session.voltage.text())
        procedure = run_procedure(
            session, "prepare_usb_service", dry_run=False, sleep=base.SLEEP, notify=base._print
        )
        cli_obd.print_procedure(procedure)
        if procedure.outcome != "ok":
            return _stop(
                session,
                vehicle_obd,
                "USB-отладка не включилась. Дальше один из двух путей:\n"
                "  1. отладка по Wi-Fi: autopilot --adb-address IP-машины:5039;\n"
                "  2. прошивка флешкой: кнопка 0-ФЛЕШКА, затем autopilot ещё раз.",
                procedure=procedure.to_json(),
            )
    bound = vehicle.device_serial
    if bound and not args.adb_address:
        # Ждать только ГУ этой машины: телефон оператора или чужое ГУ не подхватятся.
        args.serial = bound
    args.atrv_voltage = session.voltage.volts
    hooks = AutopilotHooks(
        args=args,
        session=session,
        vin=vin,
        mcu_serial=serial,
        dtc_before=codes,
        warnings=[],
        usb_procedure=procedure,
        bound_serial=bound,
    )
    hooks.warnings += warnings
    return cli_visit.run_visit(args, vehicle, hooks)


def add_parsers(sub: argparse._SubParsersAction[argparse.ArgumentParser]) -> None:
    auto = sub.add_parser("autopilot", help="визит в одну кнопку через ELS27 (АВТОПИЛОТ-ELS27)")
    auto.add_argument("--dry-run", action="store_true", help="только чтение и планы")
    auto.add_argument("--adb-address", help="IP:порт машины для отладки по Wi-Fi вместо USB")
    auto.add_argument("--wait", type=float, default=120, help="сколько секунд ждать adb")
    auto.add_argument("--only", help="модули через запятую: " + ",".join(cli_visit.MODULES))
    auto.add_argument("--no-reboot", action="store_true", help="без перезагрузки для проверки")
    auto.add_argument(
        "--hard-reset",
        action="store_true",
        help="в конце перезапустить ГУ по CAN (1003 → 1101), это закрывает служебный режим USB",
    )
    auto.add_argument(
        "--clear-dtc", action="store_true", help="стереть коды ГУ (14FFFFFF) после визита"
    )
    auto.add_argument("--yes", action="store_true", help="без вопросов перед записью")
    auto.add_argument("--answers", help="ответы оператора из JSON вместо вопросов")
    auto.add_argument("--no-questions", action="store_true", help="не задавать вопросов")
    auto.add_argument("--operator", default="оператор", help="имя оператора для реестра")
    auto.add_argument("--repo", help="папка offline_repo (по умолчанию из папки переноса)")
    cli_visit.add_visit_options(auto)
    auto.set_defaults(
        handler=cmd_autopilot,
        vin=None,
        serial=None,
        address=None,
        adb_port=CAR_ADB_PORT,
        allow_emulator=False,
        ask_address=False,
        obd_port="auto",
    )
