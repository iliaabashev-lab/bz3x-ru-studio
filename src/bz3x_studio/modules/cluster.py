"""Модуль 2: приборка.

Номер дисплея приборки берётся из паспорта (dumpsys display и зоны
CarOccupantZoneService) и перед записью сверяется с машиной заново.

Сценарий A (приборка — дисплей Android). Язык на ней меняет модуль 1:
конфигурация Android общая для всех дисплеев. Мост подсказок навигатора даёт
приложение ассистента: служба уведомлений `.cluster.NavListener` получает доступ к
уведомлениям водителя, экран `.cluster.ClusterActivity` один раз запускается на
дисплее приборки. Дальше приложение после каждой загрузки само находит дисплей
через CarOccupantZoneManager. Запуск на закрытом (FLAG_PRIVATE) дисплее система
может не разрешить shell: тогда шаг пропускается и это видно в отчёте.

Сценарий B (приборку рисует QNX) и неопределённый: запись запрещена, модуль
пишет в отчёт интерфейсы, связанные с машиной и приборкой, которые видны из Android.
"""

from __future__ import annotations

import re
from dataclasses import dataclass

from bz3x_studio.apps.catalog import CatalogApp
from bz3x_studio.car.parsers import DisplayDetail, parse_display_details, parse_occupant_displays
from bz3x_studio.contracts.rollback_manifest import (
    AppForceStop,
    AppLaunch,
    NotificationListenerSet,
    expand_component,
)
from bz3x_studio.contracts.vehicle_profile import ClusterScenario, DisplayRole, VehicleProfile
from bz3x_studio.modules import MODULE_TITLES, ModulePlan
from bz3x_studio.modules.packages import (
    InstalledApp,
    install_plan,
    read_free_bytes,
    read_installed,
    read_quiet,
    space_problem,
    with_canary,
)
from bz3x_studio.orchestrator.actions import (
    DeviceShell,
    activity_displays,
    read_listeners,
    run_checked,
)
from bz3x_studio.orchestrator.plan import PlannedStep

MODULE = "cluster"
TITLE = MODULE_TITLES[MODULE]
CLUSTER_ZONE = "INSTRUMENT_CLUSTER"
# Службы Android, через которые машина или приборка могут быть видны из Android.
_VEHICLE_SERVICE = re.compile(
    r"cluster|instrument|qnx|vehicle|gac|toyota|\bhab\b|\bivi\b|\bcar[_.]", re.IGNORECASE
)
_SERVICE_LINE = re.compile(r"^\s*\d+\s+(.+?):\s*\[", re.MULTILINE)
REPORT_LINES = 12


@dataclass(frozen=True, slots=True)
class ClusterState:
    displays: tuple[DisplayDetail, ...]
    zones: dict[int, str]
    assistant: InstalledApp | None
    listeners: frozenset[str]
    on_cluster: bool
    services: tuple[str, ...]
    cluster_service: tuple[str, ...]
    free_bytes: int | None


def read_cluster_state(
    shell: DeviceShell, profile: VehicleProfile, app: CatalogApp | None
) -> ClusterState:
    driver = profile.users.driver_user_id
    displays = parse_display_details(run_checked(shell, "dumpsys", "display"))
    zones = parse_occupant_displays(
        read_quiet(shell, "dumpsys", "car_service", "--services", "CarOccupantZoneService")
    )
    services = tuple(
        name
        for name in _SERVICE_LINE.findall(read_quiet(shell, "service", "list"))
        if _VEHICLE_SERVICE.search(name)
    )
    dump = read_quiet(shell, "dumpsys", "car_service", "--services", "InstrumentClusterService")
    cluster_lines = tuple(line.strip() for line in dump.splitlines() if line.strip())
    assistant = read_installed(shell, app.package, driver) if app is not None else None
    on_cluster = False
    if app is not None and app.cluster_activity and assistant is not None and assistant.for_driver:
        cluster = _cluster_display(profile)
        activities = read_quiet(shell, "dumpsys", "activity", "activities")
        on_cluster = cluster is not None and cluster in activity_displays(
            activities, app.cluster_activity
        )
    return ClusterState(
        displays=displays,
        zones=zones,
        assistant=assistant,
        listeners=frozenset(read_listeners(shell, driver)),
        on_cluster=on_cluster,
        services=services,
        cluster_service=cluster_lines[:REPORT_LINES],
        free_bytes=read_free_bytes(shell),
    )


def _cluster_display(profile: VehicleProfile) -> int | None:
    found = [d for d in profile.displays.android_displays if d.role is DisplayRole.CLUSTER]
    return found[0].display_id if found else None


def qnx_report(state: ClusterState) -> list[str]:
    """Что о машине и приборке видно из Android: для сценариев B и неопределённого."""
    lines: list[str] = []
    shown = ", ".join(
        f"{d.display_id} ({d.width_px}×{d.height_px}, {d.kind})" for d in state.displays
    )
    lines.append(f"Дисплеи Android: {shown or 'не прочитаны'}.")
    if state.zones:
        zones = ", ".join(f"{display}: {kind}" for display, kind in sorted(state.zones.items()))
        lines.append(f"Зоны CarOccupantZoneService: {zones}.")
    else:
        lines.append("Зоны CarOccupantZoneService не прочитаны.")
    if state.services:
        lines.append("Службы, связанные с машиной: " + ", ".join(state.services) + ".")
    else:
        lines.append("Служб, связанных с машиной и приборкой, в списке service list нет.")
    if state.cluster_service:
        lines.append("InstrumentClusterService: " + " | ".join(state.cluster_service))
    else:
        lines.append("InstrumentClusterService не отвечает или его нет.")
    return lines


def plan_cluster(
    profile: VehicleProfile,
    state: ClusterState,
    app: CatalogApp | None,
    *,
    can_hash: bool,
    planned: frozenset[str] = frozenset(),
) -> ModulePlan:
    scenario = profile.displays.scenario
    if scenario is ClusterScenario.B_QNX_ISOLATED:
        return ModulePlan(
            MODULE,
            TITLE,
            notes=tuple(qnx_report(state)),
            skipped=(
                "приборку рисует QNX: из Android в неё писать нечем, язык приборки задаёт "
                "прошивка QNX (сценарий B)"
            ),
        )
    if scenario is ClusterScenario.UNKNOWN:
        return ModulePlan(
            MODULE,
            TITLE,
            notes=tuple(qnx_report(state)),
            skipped="домен приборки не определён по паспорту: запись в приборку запрещена",
        )
    cluster = _cluster_display(profile)
    if cluster is None:
        return ModulePlan(MODULE, TITLE, problems=("в паспорте сценарий A без дисплея приборки",))
    info = next(d for d in profile.displays.android_displays if d.display_id == cluster)
    notes = [
        f"Приборка: дисплей Android {cluster} ({info.width_px}×{info.height_px}). "
        "Язык на ней меняет модуль 1: конфигурация Android общая для всех дисплеев."
    ]
    live = {display.display_id for display in state.displays}
    problems: list[str] = []
    if cluster not in live:
        problems.append(
            f"дисплея приборки {cluster} из паспорта сейчас нет в dumpsys display: "
            "снимите паспорт заново"
        )
    elif state.zones and state.zones.get(cluster) != CLUSTER_ZONE:
        problems.append(
            f"дисплей {cluster} в зонах CarOccupantZoneService сейчас "
            f"{state.zones.get(cluster, 'не указан')}, а не приборка: снимите паспорт заново"
        )
    if problems:
        return ModulePlan(MODULE, TITLE, notes=tuple(notes), problems=tuple(problems))
    if app is None:
        return ModulePlan(
            MODULE,
            TITLE,
            notes=tuple(notes),
            skipped=(
                "нет приложения ассистента ru.bz3x.assistant в оффлайн-репозитории "
                "(MISSING_ASSETS.md, раздел 2): мост подсказок навигатора не ставится"
            ),
        )
    if app.listener is None or app.cluster_activity is None:
        return ModulePlan(
            MODULE,
            TITLE,
            notes=tuple(notes),
            skipped="в APK ассистента нет компонентов моста приборки (.cluster.NavListener, "
            ".cluster.ClusterActivity)",
        )
    driver = profile.users.driver_user_id
    current = state.assistant or InstalledApp(known=False)
    install = install_plan(
        app,
        current,
        profile,
        module=MODULE,
        prefix="cluster-assistant",
        can_hash=can_hash,
        planned=planned,
    )
    if install.refused is not None:
        return ModulePlan(
            MODULE, TITLE, notes=tuple(notes), skipped=f"ассистент не ставится: {install.refused}"
        )
    notes += install.notes
    space = space_problem(state.free_bytes, install.payload_bytes)
    if space is not None:
        return ModulePlan(MODULE, TITLE, notes=tuple(notes), problems=(space,))
    steps: list[PlannedStep] = list(install.steps)
    if expand_component(app.listener) in state.listeners:
        notes.append("Доступ к уведомлениям у моста приборки уже есть.")
    else:
        steps.append(
            PlannedStep(
                step_id="cluster-listener",
                module=MODULE,
                action=NotificationListenerSet(
                    component=app.listener, user_id=driver, allowed=True
                ),
                compensation=NotificationListenerSet(
                    component=app.listener, user_id=driver, allowed=False
                ),
                optional=True,
            )
        )
    if state.on_cluster:
        notes.append("Экран моста уже открыт на приборке.")
    elif not install.steps:
        # Запуск из shell только сразу после установки: приложение ещё «остановлено», и
        # откат (force-stop) возвращает ровно исходное состояние. У работающего
        # ассистента откат запуска остановил бы и голос; экран на приборке он
        # открывает сам (PLAN.md, решение 20).
        notes.append(
            "Экран моста на приборке открывает само приложение ассистента: оно уже "
            "установлено, запуск из shell не нужен."
        )
    else:
        steps.append(
            PlannedStep(
                step_id="cluster-launch",
                module=MODULE,
                action=AppLaunch(
                    component=app.cluster_activity, user_id=driver, display_id=cluster
                ),
                compensation=AppForceStop(package=app.package, user_id=driver),
                optional=True,
            )
        )
    return ModulePlan(MODULE, TITLE, steps=with_canary(steps), notes=tuple(notes))
