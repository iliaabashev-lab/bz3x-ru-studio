"""Командная строка bZ3X-RU Studio (этап 1: реестр, контракты, оффлайн-репозиторий, двойник)."""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sqlite3
import subprocess
import sys
from collections.abc import Callable, Sequence
from dataclasses import asdict
from pathlib import Path

from bz3x_studio import __version__
from bz3x_studio.contracts.schema_export import export_schemas, stale_schemas
from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.identity import (
    InvalidVinError,
    mask_vin,
    normalize_vin,
    vehicle_key_for_vin,
    vin_check_digit,
    vin_check_digit_ok,
)
from bz3x_studio.offline_repo import (
    AssetKind,
    load_manifest,
    make_asset,
    save_manifest,
    verify_repository,
)
from bz3x_studio.paths import DataLayout, UnsafePathError
from bz3x_studio.registry import RegistryError, VehicleRegistry
from bz3x_studio.twin import blackhole
from bz3x_studio.twin.catalog import host_platform, image_abi_for_host, load_catalog
from bz3x_studio.twin.faults import (
    BLACKHOLE_PORT,
    FAULTS,
    FaultChannel,
    fill_command,
    parse_df_available_kib,
    write_simulated_voltage,
)
from bz3x_studio.twin.host import run_doctor
from bz3x_studio.twin.parity import evaluate
from bz3x_studio.twin.profile import TwinProfile, load_twin_profile
from bz3x_studio.twin.render import adb_binary, emulator_argv, twin_environment, write_avd
from bz3x_studio.twin.runner import AdbRunner, TwinCommandError, collect_parity_facts, provision
from bz3x_studio.twin.sdk import SdkInstallError, install_package

SOURCE_ROOT = Path(__file__).resolve().parents[2]
ENV_TWIN_HOME = "BZ3X_TWIN_HOME"
LOW_VOLTAGE_DEFAULT_V = 12.5
DISK_PRESSURE_LEAVE_MIB = 4096


class CliError(RuntimeError):
    """Ошибка, понятная оператору: печатается без трассировки."""


def _print(text: str = "") -> None:
    sys.stdout.write(text + "\n")


def _layout() -> DataLayout:
    layout = DataLayout.discover()
    layout.ensure()
    return layout


def _project_path(*parts: str) -> Path:
    """Файл проекта: из текущей папки, а если его там нет, из папки исходников."""
    local = Path(*parts)
    if local.exists():
        return local
    source = SOURCE_ROOT.joinpath(*parts)
    return source if source.exists() else local


def _twin_home(layout: DataLayout) -> Path:
    override = os.environ.get(ENV_TWIN_HOME)
    return Path(override) if override else layout.twin


# --- общие --------------------------------------------------------------------------


def cmd_paths(_: argparse.Namespace) -> int:
    layout = _layout()
    _print(f"Папка данных:          {layout.root}")
    _print(f"Реестр автомобилей:    {layout.registry_db}")
    _print(f"Оффлайн-репозиторий:   {layout.offline_repo}")
    _print(f"Цифровой двойник:      {_twin_home(layout)}")
    return 0


def cmd_vin(args: argparse.Namespace) -> int:
    vin = normalize_vin(args.vin)
    ok = vin_check_digit_ok(vin)
    _print(f"VIN:              {vin}")
    _print(f"Ключ автомобиля:  {vehicle_key_for_vin(vin)}")
    _print(f"Для логов:        {mask_vin(vin)}")
    _print(
        f"Контрольная цифра (позиция 9): {vin[8]}, расчёт {vin_check_digit(vin)} -> "
        + ("сходится" if ok else "НЕ СХОДИТСЯ, проверьте VIN по табличке и документам")
    )
    return 0 if ok else 2


def cmd_schemas(args: argparse.Namespace) -> int:
    directory = Path(args.dir)
    if args.action == "export":
        for path in export_schemas(directory):
            _print(f"записано: {path}")
        return 0
    stale = stale_schemas(directory)
    if stale:
        _print("Схемы устарели: " + ", ".join(stale) + ". Выполните `schemas export`.")
        return 1
    _print("Схемы совпадают с контрактами.")
    return 0


# --- реестр -------------------------------------------------------------------------


def _open_registry() -> VehicleRegistry:
    return VehicleRegistry.open(_layout().registry_db)


def cmd_registry(args: argparse.Namespace) -> int:
    if args.action == "import":
        target = _layout().registry_db
        with VehicleRegistry.import_copy(Path(args.file), target) as registry:
            _print(f"Реестр принят: {target}, автомобилей {len(registry.list_vehicles())}.")
        return 0
    with _open_registry() as registry:
        if args.action == "add-vehicle":
            vehicle = registry.register_vehicle(
                args.vin,
                model_name=args.model,
                model_year=args.year,
                color=args.color,
                owner_name=args.owner,
            )
            _print(
                f"В реестре: {vehicle.model_name} {vehicle.model_year or ''} "
                f"VIN {vehicle.vin}, ключ {vehicle.vehicle_key}"
            )
            if not vehicle.vin_check_digit_ok:
                _print("ВНИМАНИЕ: контрольная цифра VIN не сходится. Сверьте VIN с табличкой.")
            return 0
        if args.action == "list":
            vehicles = registry.list_vehicles()
            if not vehicles:
                _print(
                    "Реестр пуст. Добавьте автомобиль: registry add-vehicle --vin ... --model ..."
                )
            for vehicle in vehicles:
                visits = registry.history(vehicle.vehicle_key)
                _print(
                    f"{vehicle.vehicle_key}  {vehicle.vin}  {vehicle.model_name} "
                    f"{vehicle.model_year or ''}  {vehicle.color or ''}  "
                    f"владелец: {vehicle.owner_name or '—'}  визитов: {len(visits)}"
                )
            return 0
        if args.action == "history":
            visits = registry.history(args.vehicle_key)
            if not visits:
                _print("Визитов пока нет.")
            for visit in visits:
                build = registry.build(visit.build_row_id)
                _print(
                    f"{visit.started_at}  {visit.status:<11} PDI: {visit.pdi_status:<11} "
                    f"ПО: {build.display_id}  уровень: {visit.localization_level or '—'}  "
                    f"пакет: {visit.localization_package or '—'}  "
                    f"ассистент: {visit.assistant_version or '—'}"
                )
            return 0
        if args.action == "export":
            path = registry.export_copy(Path(args.file))
            _print(f"Реестр выгружен в {path}. На другом ноутбуке: registry import {path.name}")
            return 0
    raise CliError(f"неизвестное действие {args.action}")


# --- оффлайн-репозиторий -----------------------------------------------------------


def cmd_offline(args: argparse.Namespace) -> int:
    manifest_path = Path(args.manifest)
    repo = Path(args.repo) if args.repo else _layout().offline_repo
    manifest = load_manifest(manifest_path)
    if args.action == "add":
        asset = make_asset(
            repo,
            args.path,
            kind=AssetKind(args.kind),
            version=args.version,
            source=args.source,
            required_by=tuple(args.required_by),
            upstream_sha1=args.sha1,
            license_name=args.license,
        )
        save_manifest(manifest_path, manifest.with_asset(asset))
        _print(f"Добавлено: {asset.path}  {asset.size_bytes} байт  SHA-256 {asset.sha256}")
        return 0
    kinds = {AssetKind(kind) for kind in args.kind} if args.kind else None
    report = verify_repository(repo, manifest, only_kinds=kinds)
    _print(f"Репозиторий: {repo}. Проверено файлов: {report.checked}.")
    for title, items in (
        ("Нет файла", report.missing),
        ("Не совпадает", report.mismatched),
        ("Лишний файл", report.unexpected),
    ):
        for item in items:
            _print(f"  {title}: {item} {report.details.get(item, '')}".rstrip())
    _print("Всё совпадает с манифестом." if report.ok else "Работа заблокирована до исправления.")
    return 0 if report.ok else 1


# --- цифровой двойник ------------------------------------------------------------


def _twin_profile(args: argparse.Namespace) -> TwinProfile:
    profile = load_twin_profile(args.profile)
    vehicle_profile = getattr(args, "vehicle_profile", None)
    if vehicle_profile:
        vehicle = VehicleProfile.model_validate_json(Path(vehicle_profile).read_bytes())
        profile = profile.with_vehicle_displays(vehicle)
    ram_mb = getattr(args, "ram_mb", None)
    if ram_mb is not None:
        # Только для CI-машин с 7-8 ГБ памяти; проверки Parity от объёма памяти не зависят.
        profile = TwinProfile.model_validate({**profile.model_dump(), "ram_mb": ram_mb})
    return profile


def _runner(profile: TwinProfile, sdk_root: Path, *, harness: bool) -> AdbRunner:
    adb = adb_binary(sdk_root)
    if not adb.is_file():
        raise CliError(f"Нет {adb}. Сначала: twin sdk-install --profile {profile.name}")
    return AdbRunner(
        adb, server_port=profile.adb_server_port, serial=profile.serial, harness=harness
    )


def cmd_twin(args: argparse.Namespace) -> int:
    if args.action == "blackhole":
        _print(f"«Чёрная дыра» слушает 0.0.0.0:{args.port}. Остановка: Ctrl+C.")
        try:
            asyncio.run(blackhole.serve("0.0.0.0", args.port))  # noqa: S104 (нужен доступ из эмулятора)
        except KeyboardInterrupt:
            _print("Остановлено.")
        return 0
    layout = _layout()
    home = _twin_home(layout)
    sdk_root, avd_home = home / "sdk", home / "avd"
    profile = _twin_profile(args)
    host = host_platform()
    abi = image_abi_for_host(host[1])
    catalog = load_catalog()
    image = catalog.system_image(profile.image, abi)

    if args.action == "sdk-install":
        archives = Path(args.archives) if args.archives else None
        for package in (catalog.package("platform-tools"), catalog.package("emulator"), image):
            _print(f"Пакет {package.sdk_path} r{package.revision} ...")
            path = install_package(package, sdk_root, home / "cache", host, archives_dir=archives)
            _print(f"  готово: {path}")
        return 0
    if args.action == "doctor":
        checks = run_doctor(profile, image, sdk_root, home)
        for item in checks:
            _print(f"{'OK  ' if item.ok else 'FAIL'} {item.check_id:<13} {item.detail}")
        ready = all(item.ok for item in checks)
        _print("Ноутбук готов к запуску двойника." if ready else "Двойник здесь не запустится.")
        if not ready and not all(
            item.ok for item in checks if item.check_id in ("adb", "emulator")
        ):
            _print(f"Установите SDK: twin sdk-install --profile {profile.name} --archives <папка>")
        return 0 if ready else 1
    if args.action == "render":
        config = write_avd(profile, image, avd_home)
        _print(f"AVD {profile.avd_name}: {config}")
        if profile.uses_synthetic_displays:
            _print("Экраны синтетические. После Фазы 0 повторите с --vehicle-profile <паспорт>.")
        return 0
    if args.action == "up":
        write_avd(profile, image, avd_home)
        argv = emulator_argv(
            sdk_root,
            profile,
            headless=args.headless,
            gpu=args.gpu,
            wipe_data=args.wipe,
            skip_adb_auth=args.skip_adb_auth,
        )
        env = twin_environment(sdk_root, avd_home, profile.adb_server_port)
        log_path = layout.logs / f"{profile.avd_name}.emulator.log"
        with log_path.open("ab") as log:
            subprocess.Popen(argv, env=env, stdout=log, stderr=subprocess.STDOUT)  # noqa: S603
        _print(f"Эмулятор запущен, журнал: {log_path}. Ждём загрузку ...")
        _runner(profile, sdk_root, harness=True).wait_for_boot(timeout_s=args.boot_timeout)
        _print("Двойник загружен.")
        return 0
    if args.action == "fault":
        return _apply_fault(args, profile, lambda: _runner(profile, sdk_root, harness=True), home)
    runner = _runner(profile, sdk_root, harness=True)
    if args.action == "provision":
        state = home / "state" / f"{profile.avd_name}.json"
        driver_id = provision(runner, profile, state)
        _print(f"Профиль водителя {profile.driver_user_name}: id {driver_id}.")
        return 0
    if args.action == "parity":
        product_runner = _runner(profile, sdk_root, harness=False)
        report = evaluate(profile, collect_parity_facts(product_runner))
        for check in report.checks:
            mark = "OK  " if check.ok else "FAIL"
            _print(f"{mark} {check.check_id:<22} ожидалось: {check.expected}; есть: {check.actual}")
        if args.json:
            payload = {
                "profile": report.profile,
                "ok": report.ok,
                "checks": [asdict(check) for check in report.checks],
            }
            Path(args.json).write_text(
                json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
            )
        _print("Production-Parity подтверждён." if report.ok else "Двойник НЕ соответствует.")
        return 0 if report.ok else 1
    if args.action == "down":
        runner.emu("kill")
        _print("Двойник остановлен.")
        return 0
    raise CliError(f"неизвестное действие {args.action}")


def _apply_fault(
    args: argparse.Namespace,
    profile: TwinProfile,
    make_runner: Callable[[], AdbRunner],
    home: Path,
) -> int:
    fault = FAULTS[args.fault]
    enable = args.state == "on"
    if fault.channel is FaultChannel.VHAL and not profile.vhal_injection:
        raise CliError(f"Сбой {fault.name} требует профиль с имитацией VHAL (parity-vhal).")
    if fault.name == "low-voltage":
        volts = (LOW_VOLTAGE_DEFAULT_V if args.value is None else args.value) if enable else None
        path = write_simulated_voltage(home, volts)
        _print(f"Имитатор 12 В: {path} = {volts if volts is not None else 'нет данных'}")
        return 0
    runner = make_runner()
    if fault.name == "adb-link-drop":
        runner.run(["kill-server"], check=False)
        _print("Сервер adb двойника остановлен: операция программы должна уйти в докачку/откат.")
        return 0
    commands = list(fault.on if enable else fault.off)
    if fault.name == "disk-pressure" and enable:
        free_kib = parse_df_available_kib(runner.shell("df", "-k", "/data"))
        leave_mib = DISK_PRESSURE_LEAVE_MIB if args.value is None else int(args.value)
        commands = [fill_command(free_kib, leave_mib)]
    for command in commands:
        runner.shell(*command)
    _print(f"{fault.name}: {'включён' if enable else 'снят'}. {fault.description}")
    return 0


# --- разбор аргументов ---------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="bz3x-studio", description="bZ3X-RU Studio, этап 1")
    parser.add_argument("--version", action="version", version=__version__)
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("paths", help="показать папки данных").set_defaults(handler=cmd_paths)

    vin = sub.add_parser("vin", help="проверить VIN и показать ключ автомобиля")
    vin.add_argument("vin")
    vin.set_defaults(handler=cmd_vin)

    schemas = sub.add_parser("schemas", help="JSON Schema контрактов")
    schemas.add_argument("action", choices=["export", "check"])
    schemas.add_argument("--dir", default=str(_project_path("schemas")))
    schemas.set_defaults(handler=cmd_schemas)

    registry = sub.add_parser("registry", help="реестр автомобилей")
    reg_sub = registry.add_subparsers(dest="action", required=True)
    add = reg_sub.add_parser("add-vehicle")
    add.add_argument("--vin", required=True)
    add.add_argument("--model", required=True)
    add.add_argument("--year", type=int)
    add.add_argument("--color")
    add.add_argument("--owner")
    reg_sub.add_parser("list")
    history = reg_sub.add_parser("history")
    history.add_argument("vehicle_key")
    for name in ("export", "import"):
        reg_sub.add_parser(name).add_argument("file")
    registry.set_defaults(handler=cmd_registry)

    offline = sub.add_parser("offline", help="оффлайн-репозиторий")
    off_sub = offline.add_subparsers(dest="action", required=True)
    verify = off_sub.add_parser("verify")
    verify.add_argument("--kind", action="append", choices=[k.value for k in AssetKind])
    add_asset = off_sub.add_parser("add")
    add_asset.add_argument("path", help="путь файла внутри репозитория")
    add_asset.add_argument("--kind", required=True, choices=[k.value for k in AssetKind])
    add_asset.add_argument("--version", required=True)
    add_asset.add_argument("--source", required=True)
    add_asset.add_argument("--required-by", action="append", required=True)
    add_asset.add_argument("--sha1")
    add_asset.add_argument("--license")
    for item in (verify, add_asset):
        item.add_argument("--manifest", default=str(_project_path("offline_repo", "manifest.json")))
        item.add_argument("--repo")
    offline.set_defaults(handler=cmd_offline)

    twin = sub.add_parser("twin", help="цифровой двойник AAOS")
    twin_sub = twin.add_subparsers(dest="action", required=True)
    actions = {
        name: twin_sub.add_parser(name)
        for name in (
            "sdk-install",
            "doctor",
            "render",
            "up",
            "provision",
            "parity",
            "fault",
            "down",
        )
    }
    for name, item in actions.items():
        item.add_argument("--profile", default="parity-user")
        if name in ("render", "up"):
            item.add_argument("--vehicle-profile")
        if name in ("doctor", "render", "up"):
            item.add_argument("--ram-mb", type=int, help="память AVD, МБ (для CI)")
    actions["sdk-install"].add_argument("--archives", help="папка со скачанными архивами")
    actions["up"].add_argument("--headless", action="store_true")
    actions["up"].add_argument("--gpu", default="auto")
    actions["up"].add_argument("--wipe", action="store_true")
    actions["up"].add_argument("--skip-adb-auth", action="store_true")
    actions["up"].add_argument("--boot-timeout", type=float, default=900)
    actions["parity"].add_argument("--json")
    actions["fault"].add_argument("fault", choices=sorted(FAULTS))
    actions["fault"].add_argument("state", choices=["on", "off"])
    actions["fault"].add_argument(
        "--value",
        type=float,
        help=f"low-voltage: вольты (по умолчанию {LOW_VOLTAGE_DEFAULT_V}); "
        f"disk-pressure: сколько МиБ оставить свободными (по умолчанию {DISK_PRESSURE_LEAVE_MIB})",
    )
    hole = twin_sub.add_parser("blackhole")
    hole.add_argument("--port", type=int, default=BLACKHOLE_PORT)
    twin.set_defaults(handler=cmd_twin)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    args = build_parser().parse_args(argv)
    try:
        result: int = args.handler(args)
    except (
        CliError,
        RegistryError,
        UnsafePathError,
        InvalidVinError,
        SdkInstallError,
        TwinCommandError,
        LookupError,
        FileNotFoundError,
        ValueError,
        sqlite3.Error,
    ) as exc:
        _print(f"Ошибка: {exc}")
        return 2
    return result
