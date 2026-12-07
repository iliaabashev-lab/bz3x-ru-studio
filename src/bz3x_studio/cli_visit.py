"""Кнопка 3: визит в одну кнопку (`run`), и каталог приложений (`apps`).

Порядок визита: проверка папки переноса и файлов приложений → Фаза 0 (только
чтение) → паспорт → запреты записи → заводской архив → дозапись прерванных
прогонов → модули 1–4 → перезагрузка и проверка, что всё сохранилось → отчёт.
`--dry-run` проходит всё до планов включительно и в машину не пишет ничего:
нет визита в реестре, нет архива, нет удержания экрана.

Вспомогательные функции кнопок 2 и записи берутся из `cli` во время вызова:
так тесты подменяют подключение к машине в одном месте.
"""

from __future__ import annotations

import argparse
import dataclasses
from datetime import UTC, datetime
from pathlib import Path

from bz3x_studio import cli as base
from bz3x_studio.apps.catalog import (
    AppCatalog,
    AppRole,
    CatalogError,
    add_app,
    asset_resolver,
    load_catalog,
    verify_app_files,
)
from bz3x_studio.apps.secrets import secret_resolver, token_sha256
from bz3x_studio.backup.factory import ensure_snapshot
from bz3x_studio.bundle import find_bundle
from bz3x_studio.car.connect import CAR_ADB_PORT, CarConnectError
from bz3x_studio.car.device import DebugLog
from bz3x_studio.car.phase0 import (
    Capabilities,
    capabilities,
    capability_lines,
    outputs,
    run_phase0,
    save_phase0,
)
from bz3x_studio.car.survey import SurveyFacts, analyze, vin_verdict
from bz3x_studio.contracts.vehicle_profile import VehicleProfile
from bz3x_studio.identity import mask_vin
from bz3x_studio.introspector.profile_builder import ProfileBuildError, build_profile
from bz3x_studio.localization.center import MODULE as CENTER_MODULE
from bz3x_studio.localization.center import (
    LocalizationPlanError,
    plan_center,
    read_center_state,
)
from bz3x_studio.modules import MODULE_TITLES, ModulePlan, size_text
from bz3x_studio.modules.apps import plan_apps, read_apps_state
from bz3x_studio.modules.cluster import plan_cluster, read_cluster_state
from bz3x_studio.modules.voice import plan_voice, read_voice_state
from bz3x_studio.orchestrator.actions import SESSION_LEDGER, ActionContext, Device, describe_action
from bz3x_studio.orchestrator.preflight import factory_ref, open_visit
from bz3x_studio.orchestrator.report import VisitReport, write_report
from bz3x_studio.orchestrator.session import LEASE_FILE, write_session
from bz3x_studio.orchestrator.visit import (
    ModuleOutcome,
    Rebootable,
    applied_runs,
    execute_module,
    finish_runs,
    heartbeat_from,
    install_packages,
    locale_problem,
    unfinished_runs,
    verify_persistence,
    wait_until_booted,
)
from bz3x_studio.registry import Vehicle

MODULES = ("center", "cluster", "voice", "apps")
CENTER_TITLE = MODULE_TITLES["center"]
# Приложения раздела 5.1 ТЗ, которых ждёт визит (MISSING_ASSETS.md, раздел 1).
EXPECTED_APPS = {
    "ru.vk.store": "RuStore",
    "ru.yandex.yandexnavi": "Яндекс Навигатор",
    "ru.yandex.music": "Яндекс Музыка",
}
SCENARIOS = {
    "A": "отдельный дисплей Android (сценарий A)",
    "B": "рисует QNX, из Android не видна (сценарий B)",
    "unknown": "домен не определён",
}


def _repo(args: argparse.Namespace) -> Path:
    return Path(args.repo) if args.repo else find_bundle().offline_repo


# --- каталог приложений ------------------------------------------------------------------


def cmd_apps(args: argparse.Namespace) -> int:
    repo = _repo(args)
    if args.action == "add":
        try:
            app = add_app(
                repo, Path(args.path), assistant=args.assistant, background=args.background
            )
        except CatalogError as exc:
            raise base.CliError(str(exc)) from exc
        base._print(
            f"Добавлено: {app.package} {app.version_name or ''} (versionCode {app.version_code}), "
            f"файлов {len(app.files)}, {size_text(app.size_bytes)}."
        )
        if app.grants:
            base._print("Разрешения, которые программа выдаст: " + ", ".join(app.grants))
        if app.background:
            base._print("Работа в фоне: разрешается (appops и белый список энергосбережения).")
        for warning in app.warnings:
            base._print(f"  ВНИМАНИЕ: {warning}")
        return 0
    catalog = load_catalog(repo)
    if not catalog.apps:
        base._print(f"Каталог {repo} пуст: приложений для установки нет (MISSING_ASSETS.md).")
        return 0
    broken = 0
    for app in catalog.apps:
        problems = verify_app_files(repo, app)
        broken += bool(problems)
        role = "ассистент" if app.role is AppRole.ASSISTANT else "приложение"
        state = "файлы целы" if not problems else "; ".join(problems)
        base._print(
            f"{app.package} {app.version_name or ''} ({app.version_code}), {role}, "
            f"{size_text(app.size_bytes)}: {state}"
        )
    return 2 if broken else 0


def asset_check(repo: Path, catalog: AppCatalog) -> tuple[list[str], AppCatalog]:
    """Перед визитом: каких файлов нет; приложения с повреждёнными файлами не ставятся."""
    lines: list[str] = []
    good = []
    for app in catalog.apps:
        problems = verify_app_files(repo, app)
        if problems:
            lines.append(
                f"{app.package} не будет установлен: " + "; ".join(problems) + ". "
                "Положите файлы заново командой apps add."
            )
            continue
        good.append(app)
    if not any(app.role is AppRole.ASSISTANT for app in good):
        lines.append(
            "Нет приложения ассистента ru.bz3x.assistant (MISSING_ASSETS.md, раздел 2): "
            "модули 2 и 3 будут пропущены."
        )
    missing = [
        name for package, name in EXPECTED_APPS.items() if all(a.package != package for a in good)
    ]
    if missing:
        lines.append("Нет APK: " + ", ".join(missing) + " (MISSING_ASSETS.md, раздел 1).")
    return lines, AppCatalog(apps=tuple(good))


# --- визит ------------------------------------------------------------------------------


def _modules(text: str | None) -> tuple[str, ...]:
    if not text:
        return MODULES
    chosen = tuple(item.strip() for item in text.split(",") if item.strip())
    unknown = sorted(set(chosen) - set(MODULES))
    if unknown:
        raise base.CliError(
            f"Неизвестные модули: {', '.join(unknown)}. Есть: {', '.join(MODULES)}."
        )
    return tuple(module for module in MODULES if module in chosen)


def plan_module(
    module: str,
    device: Device,
    profile: VehicleProfile,
    caps: Capabilities,
    catalog: AppCatalog,
    planned: frozenset[str],
) -> ModulePlan:
    sdk = profile.build.sdk_int
    can_hash = caps.has_sha256sum
    if module == "center":
        try:
            center = plan_center(
                profile, read_center_state(device, profile), can_hide=caps.can_hide
            )
        except LocalizationPlanError as exc:
            return ModulePlan(CENTER_MODULE, CENTER_TITLE, problems=(str(exc),))
        return ModulePlan(CENTER_MODULE, CENTER_TITLE, center.steps, center.notes, center.problems)
    assistant = catalog.assistant
    if module == "cluster":
        state = read_cluster_state(device, profile, assistant)
        return plan_cluster(profile, state, assistant, can_hash=can_hash, planned=planned)
    if module == "voice":
        voice = read_voice_state(device, profile, assistant)
        return plan_voice(
            profile,
            voice,
            assistant,
            sdk=sdk,
            can_hash=can_hash,
            planned=planned,
            token_sha256=token_sha256(),
        )
    apps = catalog.regular
    found = read_apps_state(device, profile, apps)
    return plan_apps(profile, found, apps, sdk=sdk, can_hash=can_hash, planned=planned)


def print_plan(plan: ModulePlan) -> None:
    base._print()
    if plan.skipped:
        base._print(f"{plan.title}: пропущен, {plan.skipped}.")
    elif plan.problems:
        base._print(f"{plan.title}: запись запрещена.")
    else:
        base._print(f"{plan.title}. Шагов: {len(plan.steps)}.")
    for number, step in enumerate(plan.steps, start=1):
        base._print(f"  {number}. {describe_action(step.action)}")
        base._print(f"     откат: {describe_action(step.compensation)}")
    for note in plan.notes:
        base._print(f"  Заметка: {note}")
    for problem in plan.problems:
        base._print(f"  СТОП: {problem}")


@dataclasses.dataclass(frozen=True, slots=True)
class _Context:
    args: argparse.Namespace
    device: Device
    serial: str
    vehicle: Vehicle
    directory: Path
    report: VisitReport
    catalog: AppCatalog
    repo: Path
    modules: tuple[str, ...]


def cmd_run(args: argparse.Namespace) -> int:
    layout = base._layout()
    with base._open_registry() as registry:
        vehicle = base._pick_vehicle(registry, args.vin)
    modules = _modules(args.only)
    repo = _repo(args)
    try:
        listed = load_catalog(repo)
    except CatalogError as exc:
        raise base.CliError(str(exc)) from exc
    preflight, catalog = asset_check(repo, listed)
    stamp = datetime.now(UTC).strftime("%Y%m%d-%H%M%SZ")
    visits_dir = layout.vehicle_dir(vehicle.vehicle_key) / "phase0"
    directory = visits_dir / stamp
    # Два нажатия в одну секунду не должны писать отчёт в одну папку.
    number = 2
    while directory.exists():
        directory = visits_dir / f"{stamp}-{number}"
        number += 1
    directory.mkdir(parents=True)
    stamp = directory.name
    model = f"{vehicle.model_name} {vehicle.model_year or ''}".strip()
    report = VisitReport(
        stamp=stamp,
        model=model,
        vin_masked=mask_vin(vehicle.vin),
        dry_run=args.dry_run,
        preflight=preflight,
        excluded=[app.package for app in listed.apps if app not in catalog.apps],
        debug_log=directory / "debug.jsonl",
    )
    base._print(f"Машина по документам: {model}, VIN {report.vin_masked}")
    for line in preflight:
        base._print(f"  ВНИМАНИЕ: {line}")
    log = DebugLog(directory / "debug.jsonl")
    try:
        with base._car_session(args, log) as (device, serial):
            report.serial = serial
            context = _Context(
                args, device, serial, vehicle, directory, report, catalog, repo, modules
            )
            code = _visit(context)
    except Exception as exc:
        report.stop = report.stop or str(exc)
        write_report(directory, report)
        raise
    finally:
        log.close()
    path = write_report(directory, report)
    base._print()
    base._print(report.render())
    base._print(f"Отчёт сохранён: {path}")
    return code


def _visit(context: _Context) -> int:
    args, device, report = context.args, context.device, context.report
    base._print(
        f"Машина на связи ({context.serial}). Читаю данные, в машине ничего не меняется ..."
    )
    probes = run_phase0(device)
    if not probes["getprop"].ok:
        raise CarConnectError(
            "Связь с машиной пропала во время чтения: "
            + (probes["getprop"].stderr.strip() or "нет ответа")
            + ". Проверьте кабель и нажмите кнопку ещё раз."
        )
    save_phase0(probes, context.directory)
    caps = capabilities(probes)
    report.capabilities = [f"{level}: {text}" for level, text in capability_lines(caps)]
    problems = caps.problems()
    if problems:
        report.stop = " ".join(problems)
        return 2
    emulator = context.serial.startswith("emulator-")
    vin_item = vin_verdict(base._vhal_vin(probes), context.vehicle.vin, emulator=emulator)
    if vin_item.level == "СТОП":
        report.stop = vin_item.text
        return 2
    answers = base._operator_answers(args)
    if answers is None:
        report.stop = (
            "Нет ответов оператора о машине: запустите кнопку в окне терминала или с --answers."
        )
        return 2
    (context.directory / "answers.json").write_text(answers.to_json(), encoding="utf-8")
    try:
        built = build_profile(
            probes,
            caps,
            answers,
            registry_vin=context.vehicle.vin,
            hide_list=find_bundle().hide_list(),
            captured_at=datetime.now(UTC),
            trust_vhal_vin=not emulator,
        )
    except ProfileBuildError as exc:
        report.stop = f"Паспорт машины не собран: {exc}"
        return 2
    profile = built.profile
    (context.directory / base.PROFILE_FILE).write_text(
        profile.model_dump_json(indent=1) + "\n", encoding="utf-8"
    )
    report.fingerprint = profile.build.fingerprint
    report.driver_user_id = profile.users.driver_user_id
    report.scenario = SCENARIOS[profile.displays.scenario.value]
    report.preflight += built.notes
    blockers = profile.write_blockers()
    report.preflight += [f"Запись запрещена: {blocker.message}" for blocker in blockers]
    if args.dry_run:
        return _dry_run(context, profile, caps)
    if blockers:
        report.stop = "Запись в машину запрещена, пока причины выше не устранены."
        return 2
    return _write(context, profile, caps, facts=analyze(outputs(probes)), emulator=emulator)


def _dry_run(context: _Context, profile: VehicleProfile, caps: Capabilities) -> int:
    planned: frozenset[str] = frozenset()
    for module in context.modules:
        plan = plan_module(module, context.device, profile, caps, context.catalog, planned)
        print_plan(plan)
        context.report.outcomes.append(ModuleOutcome(plan, dry_run=True))
        planned |= install_packages(plan)
    base._print()
    base._print("Сухой прогон: в машину ничего не записано.")
    return context.report.exit_code()


def _write(
    context: _Context,
    profile: VehicleProfile,
    caps: Capabilities,
    *,
    facts: SurveyFacts,
    emulator: bool,
) -> int:
    args, device, report = context.args, context.device, context.report
    stops = [
        item.text
        for item in base._record_in_registry(context.vehicle, facts, emulator=emulator)
        if item.level == "СТОП"
    ]
    if stops:
        report.stop = " ".join(stops)
        return 2
    layout = base._layout()
    vehicle_dir = layout.vehicle_dir(profile.vehicle_key)
    with base._open_registry() as registry:
        visit = open_visit(registry, profile.vehicle_key) or registry.start_visit(
            profile, args.operator
        )
        packages = [p.name for p in profile.packages if p.hide_confirmation is not None]
        backup = ensure_snapshot(
            device,
            registry,
            data_root=layout.root,
            vehicle_dir=vehicle_dir,
            profile=profile,
            visit_id=visit.visit_id,
            kind="FACTORY_ORIGINAL",
            packages=packages,
            notify=base._print,
        )
    report.preflight.append(
        f"Заводской архив {'снят' if backup.created else 'уже был'}: "
        f"{backup.backup.archive_relpath}."
    )
    factory = factory_ref(backup.backup)
    with write_session(device, vehicle_dir / LEASE_FILE, base._print):
        watchdog = base._watchdog(device, profile.users.driver_user_id)
        ctx = ActionContext(
            device,
            assets=asset_resolver(context.repo, context.catalog),
            heartbeat=heartbeat_from(watchdog.guard),
            sessions_file=vehicle_dir / SESSION_LEDGER,
            secrets=secret_resolver(),
        )
        pending = unfinished_runs(vehicle_dir, visit.visit_id)
        if pending:
            report.resumed = finish_runs(
                pending,
                ctx=ctx,
                guard=watchdog.guard,
                canary_ok=watchdog.canary_ok,
                notify=base._print,
            )
            last = report.resumed[-1]
            if last.outcome != "applied":
                word = "снова на паузе" if last.outcome == "paused" else "откатился"
                report.stop = (
                    f"Прогон модуля {last.module} {word}: {last.detail}. "
                    "Устраните причину и нажмите кнопку ещё раз."
                )
                return 2
        for module in context.modules:
            plan = plan_module(module, device, profile, caps, context.catalog, frozenset())
            print_plan(plan)
            if plan.skipped or plan.problems or not plan.steps:
                report.outcomes.append(ModuleOutcome(plan))
                continue
            question = f"{plan.title}: записать в машину шагов {len(plan.steps)}?"
            if not base._confirm(question, assume_yes=args.yes):
                report.outcomes.append(
                    ModuleOutcome(dataclasses.replace(plan, skipped="оператор отказался от записи"))
                )
                continue
            outcome = execute_module(
                plan,
                ctx=ctx,
                profile=profile,
                factory=factory,
                vehicle_dir=vehicle_dir,
                visit_id=visit.visit_id,
                guard=watchdog.guard,
                canary_ok=watchdog.canary_ok,
                notify=base._print,
                level="1B" if module == "center" else None,
            )
            report.outcomes.append(outcome)
            if outcome.stopped:
                report.stop = (
                    f"{plan.title}: {outcome.summary}. Нажмите кнопку ещё раз: "
                    "программа продолжит с того же места."
                )
                return 2
        directories = applied_runs(vehicle_dir, visit.visit_id)
        if directories:
            wrote = bool(report.resumed) or any(o.result for o in report.outcomes)
            _reboot_and_verify(context, ctx, profile, directories, wrote=wrote)
    return report.exit_code()


def _reboot_and_verify(
    context: _Context,
    ctx: ActionContext,
    profile: VehicleProfile,
    directories: list[Path],
    *,
    wrote: bool,
) -> None:
    args, device, report = context.args, context.device, context.report
    if not wrote and locale_problem(ctx, directories) is None:
        # Повторное нажатие ничего не записало, язык уже применён: перезагрузка не нужна,
        # записанное раньше проверяется на месте.
        report.reboot = "не нужна: в этот раз ничего не записано, язык уже применён."
        report.persistence_title = "Проверка записанного раньше"
        report.persistence = verify_persistence(ctx, directories)
        return
    later = "Язык экрана сменится после перезапуска магнитолы."
    if args.no_reboot:
        report.reboot = f"не выполнялась (--no-reboot). {later}"
        return
    if not isinstance(device, Rebootable):
        report.reboot = f"канал связи не умеет перезагружать машину. {later}"
        return
    question = (
        "Перезагрузить магнитолу и проверить, что всё сохранилось? "
        "Оператор подтвердил, что скачанного обновления нет"
    )
    if not base._confirm(question, assume_yes=args.yes):
        report.reboot = f"оператор отказался. {later}"
        return
    problem = wait_until_booted(
        device,
        device,
        driver_user_id=profile.users.driver_user_id,
        sleep=base.SLEEP,
        notify=base._print,
    )
    if problem is not None:
        report.reboot = problem
        report.stop = (
            f"Проверка после перезагрузки не выполнена: {problem}. Когда магнитола "
            "загрузится, подключите её и нажмите кнопку ещё раз: программа проверит записанное."
        )
        return
    report.reboot = "выполнена, магнитола загрузилась, на экране водитель."
    found = verify_persistence(ctx, directories)
    locale = locale_problem(ctx, directories)
    if locale is not None:
        found.append(locale)
    report.persistence = found


# --- разбор аргументов --------------------------------------------------------------------


def add_parsers(sub: argparse._SubParsersAction[argparse.ArgumentParser]) -> None:
    apps = sub.add_parser("apps", help="каталог приложений оффлайн-репозитория")
    apps_sub = apps.add_subparsers(dest="action", required=True)
    add = apps_sub.add_parser("add", help="принять APK или папку split APK в каталог")
    add.add_argument("path", help="файл .apk или папка с base.apk и split_*.apk")
    add.add_argument("--assistant", action="store_true", help="это приложение ассистента")
    add.add_argument(
        "--background",
        action=argparse.BooleanOptionalAction,
        default=None,
        help="разрешить работу в фоне (по умолчанию для навигатора, музыки и ассистента)",
    )
    listing = apps_sub.add_parser("list", help="приложения каталога и целость файлов")
    for item in (add, listing):
        item.add_argument("--repo", help="папка offline_repo (по умолчанию из папки переноса)")
    apps.set_defaults(handler=cmd_apps)

    run = sub.add_parser("run", help="кнопка 3: визит в одну кнопку, модули 1–4")
    run.add_argument("--dry-run", action="store_true", help="только планы, в машину ни байта")
    run.add_argument("--yes", action="store_true", help="без вопросов перед записью")
    run.add_argument("--only", help="модули через запятую: " + ",".join(MODULES))
    run.add_argument(
        "--no-reboot", action="store_true", help="не перезагружать магнитолу для проверки"
    )
    run.add_argument("--repo", help="папка offline_repo (по умолчанию из папки переноса)")
    run.add_argument("--vin", help="если в реестре несколько машин")
    run.add_argument("--answers", help="ответы оператора из JSON вместо вопросов")
    run.add_argument("--no-questions", action="store_true", help="не задавать вопросов")
    run.add_argument("--operator", default="оператор", help="имя оператора для реестра")
    run.add_argument("--address", help="IP машины для отладки по Wi-Fi")
    run.add_argument("--serial", help="serial устройства adb, если подключено несколько")
    run.add_argument("--adb-port", type=int, default=CAR_ADB_PORT)
    run.add_argument("--wait", type=float, default=180, help="сколько секунд ждать машину")
    run.add_argument("--allow-emulator", action="store_true", help="двойник вместо машины")
    run.add_argument("--ask-address", action="store_true", help="спросить IP для Wi-Fi")
    run.set_defaults(handler=cmd_run)
