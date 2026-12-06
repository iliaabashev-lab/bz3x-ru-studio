"""Отчёт визита на русском: что прочитано, что записано, что пропущено и почему.

VIN в отчёте маскируется: отчёт уходит владельцу машины и может попасть в
переписку, а полный VIN хранится только в реестре.
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass, field
from pathlib import Path

from bz3x_studio.localization.center import MODULE as CENTER_RUN_MODULE
from bz3x_studio.modules import MODULE_TITLES
from bz3x_studio.orchestrator.actions import describe_action
from bz3x_studio.orchestrator.executor import STATE_LABELS
from bz3x_studio.orchestrator.plan import load_run
from bz3x_studio.orchestrator.visit import ModuleOutcome, Resumed, run_states

REPORT_FILE = "visit-report.txt"


@dataclass(slots=True)
class VisitReport:
    """Собирается по ходу визита; render() даёт текст даже при остановке на полпути."""

    stamp: str
    model: str
    vin_masked: str
    dry_run: bool
    serial: str | None = None
    fingerprint: str | None = None
    driver_user_id: int | None = None
    scenario: str | None = None
    preflight: list[str] = field(default_factory=list)
    # Приложения каталога с повреждёнными файлами: в визит не пошли.
    excluded: list[str] = field(default_factory=list)
    capabilities: list[str] = field(default_factory=list)
    resumed: list[Resumed] = field(default_factory=list)
    outcomes: list[ModuleOutcome] = field(default_factory=list)
    persistence: list[str] | None = None
    persistence_title: str = "Проверка после перезагрузки"
    reboot: str | None = None
    stop: str | None = None
    debug_log: Path | None = None

    @property
    def attention(self) -> list[str]:
        """Что не записано или не сохранилось: из-за этого код выхода 1."""
        found = [f"{o.plan.title}: не записан" for o in self.outcomes if o.plan.problems]
        found += [f"{package}: файлы в каталоге повреждены" for package in self.excluded]
        found += self.persistence or []
        return found

    def exit_code(self) -> int:
        """0 готово, 1 записано или сохранилось не всё, 2 остановка."""
        if self.stop:
            return 2
        return 1 if self.attention else 0

    def verdict(self) -> str:
        if self.stop:
            return (
                "ИТОГ: работа не закончена. Устраните причину остановки и нажмите кнопку ещё раз."
            )
        attention = self.attention
        if self.dry_run:
            head = "ИТОГ: сухой прогон закончен, в машину ничего не записано."
            return head + (" Помешает записи: " + "; ".join(attention) + "." if attention else "")
        if attention:
            return "ИТОГ: записано не всё: " + "; ".join(attention) + "."
        skipped = any(
            o.plan.skipped or (o.result is not None and o.result.skipped) for o in self.outcomes
        )
        return "ИТОГ: готово." + (" Пропущенное перечислено выше с причиной." if skipped else "")

    def render(self) -> str:
        lines = [
            f"Отчёт визита {self.stamp}",
            "Режим: сухой прогон, в машину ничего не записано."
            if self.dry_run
            else "Режим: запись в машину с журналом отката.",
            f"Машина: {self.model}, VIN {self.vin_masked}",
        ]
        if self.serial:
            lines.append(f"Магнитола: {self.serial}")
        if self.fingerprint:
            lines.append(f"ПО: {self.fingerprint}")
        if self.driver_user_id is not None:
            lines.append(f"Профиль водителя: пользователь {self.driver_user_id}")
        if self.scenario:
            lines.append(f"Приборка: {self.scenario}")
        _section(lines, "Перед началом", self.preflight)
        _section(lines, "Что машина разрешает", self.capabilities)
        if self.resumed:
            lines += ["", "Дописано после паузы:"]
            lines += [
                f"  {module_title(item.module)}: "
                f"{_resumed_word(item.outcome)} {item.detail}".rstrip()
                for item in self.resumed
            ]
        for outcome in self.outcomes:
            lines += ["", f"{outcome.plan.title}: {outcome.summary}"]
            lines += _steps(outcome)
            lines += [f"  Заметка: {note}" for note in outcome.plan.notes]
        if self.reboot:
            lines += ["", f"Перезагрузка: {self.reboot}"]
        if self.persistence is not None:
            lines += ["", f"{self.persistence_title}:"]
            if self.persistence:
                lines += [f"  НЕ СОХРАНИЛОСЬ: {item}" for item in self.persistence]
            else:
                lines.append("  Все записанные шаги на месте.")
        if self.stop:
            lines += ["", f"ОСТАНОВКА: {self.stop}"]
        lines += ["", self.verdict()]
        if self.debug_log is not None:
            lines += ["", f"Журнал команд adb: {self.debug_log}"]
        return "\n".join(lines) + "\n"


def module_title(module: str) -> str:
    """Имя модуля для оператора; прогон модуля 1 хранится под именем localization.center."""
    return MODULE_TITLES.get("center" if module == CENTER_RUN_MODULE else module, module)


def _section(lines: list[str], title: str, items: Sequence[str]) -> None:
    if items:
        lines += ["", f"{title}:"]
        lines += [f"  {item}" for item in items]


def _resumed_word(outcome: str) -> str:
    return {"applied": "записан", "paused": "снова пауза", "rolled_back": "откат дописан"}.get(
        outcome, outcome
    )


def _steps(outcome: ModuleOutcome) -> list[str]:
    if outcome.directory is None:
        return [f"  - {describe_action(step.action)}" for step in outcome.plan.steps]
    manifest, _info = load_run(outcome.directory)
    states = run_states(outcome.directory, manifest)
    lines = [f"  Прогон: {outcome.directory.name}"]
    skipped = dict(outcome.result.skipped) if outcome.result is not None else {}
    for step in manifest.steps:
        label = STATE_LABELS[states[step.seq]]
        line = f"  {step.seq}. {label}: {describe_action(step.action)}"
        if step.seq in skipped:
            line += f" ({skipped[step.seq]})"
        lines.append(line)
    return lines


def write_report(directory: Path, report: VisitReport) -> Path:
    path = directory / REPORT_FILE
    path.write_text(report.render(), encoding="utf-8")
    return path
