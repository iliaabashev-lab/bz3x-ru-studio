"""Модули 2–4 и общий вид плана модуля для запуска в одну кнопку."""

from __future__ import annotations

from dataclasses import dataclass

from bz3x_studio.orchestrator.plan import PlannedStep


@dataclass(frozen=True, slots=True)
class ModulePlan:
    """План одного модуля. skipped: модуль не пишет ничего, причина для отчёта.

    problems: план расходится с машиной, запись этого модуля запрещена.
    """

    module: str
    title: str
    steps: tuple[PlannedStep, ...] = ()
    notes: tuple[str, ...] = ()
    problems: tuple[str, ...] = ()
    skipped: str | None = None
