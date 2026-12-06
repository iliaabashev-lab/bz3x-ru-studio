"""Модуль 1: русификация центрального экрана 14,6", уровень 1Б.

Уровень 1Б обходится без оверлеев и root, поэтому подходит и для Android 11
(сборка из пакета обновления, см. PLAN.md), и для AAOS 14 двойника. План из двух
частей:

1. Языки профиля водителя `ru-RU,en-US` в пользовательской настройке
   `system_locales`. Android применяет её при запуске профиля, поэтому язык
   меняется после перезапуска магнитолы. Приложение без русских строк берёт
   английские, а не китайские строки по умолчанию.
2. Скрытие медиаприложений, которые оператор подтвердил в паспорте (раздел 2.3
   ТЗ): только категория media, не пакеты производителя и Android.

Перед планом состояние машины читается заново: шаг, который уже выполнен,
в план не попадает, а компенсация хранит то значение, что было в машине.
"""

from __future__ import annotations

from dataclasses import dataclass

from bz3x_studio.contracts.rollback_manifest import (
    EnabledState,
    PackageSetEnabled,
    PackageSetHidden,
    SettingPut,
    SettingRestore,
)
from bz3x_studio.contracts.vehicle_profile import (
    HidePolicy,
    LocalizationLevel,
    PackageRecord,
    VehicleProfile,
    allowed_localization_levels,
)
from bz3x_studio.orchestrator.actions import (
    DeviceShell,
    read_package_user_state,
    read_setting,
)
from bz3x_studio.orchestrator.plan import PlannedStep

MODULE = "localization.center"
TARGET_LOCALES = ("ru-RU", "en-US")
SYSTEM_LOCALES_KEY = "system_locales"


class LocalizationPlanError(ValueError):
    """План для этой машины не строится: причина в тексте."""


@dataclass(frozen=True, slots=True)
class CenterState:
    """Состояние машины для плана; читается только чтением."""

    system_locales: str | None
    hidden: frozenset[str] = frozenset()
    missing: frozenset[str] = frozenset()
    # enabled= из dumpsys для кандидатов на скрытие: 0 по умолчанию, 1 включён, 2-4 выключен.
    enabled: tuple[tuple[str, int | None], ...] = ()

    def enabled_code(self, package: str) -> int | None:
        return dict(self.enabled).get(package)


@dataclass(frozen=True, slots=True)
class CenterPlan:
    level: LocalizationLevel
    steps: tuple[PlannedStep, ...]
    notes: tuple[str, ...]
    # Расхождения паспорта с машиной: запись по такому плану запрещена.
    problems: tuple[str, ...] = ()


def target_locales() -> str:
    return ",".join(TARGET_LOCALES)


def hide_candidates(profile: VehicleProfile) -> tuple[PackageRecord, ...]:
    """Медиаприложения, скрытие которых оператор подтвердил, по имени пакета."""
    found = [
        package
        for package in profile.packages
        if package.hide_policy is HidePolicy.HIDEABLE_CONFIRMED and package.enabled_for_driver
    ]
    return tuple(sorted(found, key=lambda package: package.name))


def read_center_state(shell: DeviceShell, profile: VehicleProfile) -> CenterState:
    driver = profile.users.driver_user_id
    locales = read_setting(shell, "system", SYSTEM_LOCALES_KEY, driver)
    hidden: set[str] = set()
    missing: set[str] = set()
    enabled: list[tuple[str, int | None]] = []
    for package in hide_candidates(profile):
        state = read_package_user_state(shell, package.name, driver)
        if state is None or not state.installed:
            missing.add(package.name)
            continue
        enabled.append((package.name, state.enabled))
        if state.hidden or (state.enabled is not None and state.enabled >= 2):
            hidden.add(package.name)
    return CenterState(locales, frozenset(hidden), frozenset(missing), tuple(enabled))


def plan_center(
    profile: VehicleProfile,
    state: CenterState,
    *,
    level: LocalizationLevel = LocalizationLevel.L1B,
    can_hide: bool | None = None,
) -> CenterPlan:
    """can_hide: проба прав сказала, пускают ли shell к pm hide; None, если неизвестно.

    Скрытие идёт двумя необязательными шагами: pm hide и запасной pm disable-user.
    Если проба показала, что pm hide недоступен, остаётся только запасной путь.
    """
    allowed = allowed_localization_levels(profile.security, profile.overlays)
    if level not in allowed:
        raise LocalizationPlanError(
            f"Уровень {level.value} этой машине недоступен, права допускают "
            + ", ".join(item.value for item in allowed)
            + "."
        )
    if level is not LocalizationLevel.L1B:
        raise LocalizationPlanError(
            f"План уровня {level.value} пока не строится: оверлеи и правка разделов идут "
            "отдельным этапом (PLAN.md). Используйте уровень 1B."
        )
    driver = profile.users.driver_user_id
    steps: list[PlannedStep] = []
    notes: list[str] = []
    problems: list[str] = []
    target = target_locales()
    if state.system_locales == target:
        notes.append(f"Языки профиля водителя уже {target}.")
    else:
        steps.append(
            PlannedStep(
                step_id="center-locale",
                module=MODULE,
                action=SettingPut(
                    namespace="system", key=SYSTEM_LOCALES_KEY, user_id=driver, value=target
                ),
                compensation=SettingRestore(
                    namespace="system",
                    key=SYSTEM_LOCALES_KEY,
                    user_id=driver,
                    previous_value=state.system_locales,
                ),
                canary=True,
            )
        )
    index = 0
    for package in hide_candidates(profile):
        if package.name in state.missing:
            problems.append(
                f"{package.name} в паспорте есть, а в машине у водителя не установлен: "
                "паспорт устарел, снимите его заново."
            )
            continue
        if package.name in state.hidden:
            notes.append(f"{package.name} уже скрыт или отключён.")
            continue
        index += 1
        hide_id = f"center-hide-{index:02d}"
        first = not steps
        if can_hide is not False:
            steps.append(
                PlannedStep(
                    step_id=hide_id,
                    module=MODULE,
                    action=PackageSetHidden(package=package.name, user_id=driver, hidden=True),
                    compensation=PackageSetHidden(
                        package=package.name, user_id=driver, hidden=False
                    ),
                    canary=first,
                    optional=True,
                )
            )
        previous: EnabledState = "enabled" if state.enabled_code(package.name) == 1 else "default"
        steps.append(
            PlannedStep(
                step_id=f"center-disable-{index:02d}",
                module=MODULE,
                action=PackageSetEnabled(
                    package=package.name, user_id=driver, state="disabled_user"
                ),
                compensation=PackageSetEnabled(
                    package=package.name, user_id=driver, state=previous
                ),
                canary=first and can_hide is False,
                optional=True,
                fallback_for=hide_id if can_hide is not False else None,
            )
        )
    if can_hide is False and index:
        notes.append(
            "pm hide на этой сборке закрыт для shell: приложения отключаются pm disable-user."
        )
    return CenterPlan(level=level, steps=tuple(steps), notes=tuple(notes), problems=tuple(problems))
