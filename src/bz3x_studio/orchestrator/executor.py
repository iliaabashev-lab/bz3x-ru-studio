"""Исполнитель манифеста: шаги по порядку, журнал до и после действия, откат при сбое.

Состояния шага идут по TRANSITIONS из контракта: PLANNED -> INTENT_LOGGED ->
APPLYING -> APPLIED -> VERIFIED. Повторный запуск после обрыва продолжает с того
же состояния: действия идемпотентны, поэтому шаг в APPLYING выполняется заново.
Ошибка команды или расхождение при проверке пишется как FAILED, и все начатые
шаги откатываются в обратном порядке. Пропажа связи ставит запись на паузу.
"""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from typing import Literal

from bz3x_studio.contracts.rollback_manifest import RollbackManifest, StepState, WalStep
from bz3x_studio.orchestrator.actions import (
    SUPPORTED_KINDS,
    ActionError,
    DeviceLost,
    DeviceShell,
    UnsupportedAction,
    apply_action,
    describe_action,
    verify_action,
)
from bz3x_studio.orchestrator.journal import WalJournal

# Причина остановиться перед следующим шагом (просадка питания и т. п.) или None.
Guard = Callable[[], str | None]
# Оператор смотрит на машину после пробных шагов: True, если всё в порядке.
CanaryCheck = Callable[[tuple[WalStep, ...]], bool]

_ROLLBACK_STATES = frozenset({StepState.FAILED, StepState.COMPENSATING, StepState.COMPENSATED})

STATE_LABELS: dict[StepState, str] = {
    StepState.PLANNED: "не начат",
    StepState.INTENT_LOGGED: "начат",
    StepState.APPLYING: "пишется",
    StepState.APPLIED: "записан",
    StepState.VERIFIED: "проверен",
    StepState.FAILED: "сбой",
    StepState.COMPENSATING: "откатывается",
    StepState.COMPENSATED: "откачен",
}


class ExecutionError(RuntimeError):
    """Запись или откат не могут продолжаться без оператора."""


Outcome = Literal["applied", "paused", "rolled_back"]


@dataclass(frozen=True, slots=True)
class RunResult:
    outcome: Outcome
    verified: tuple[int, ...] = ()
    failed_step: int | None = None
    reason: str | None = None
    compensated: tuple[int, ...] = ()


def _no_pause() -> str | None:
    return None


def _canary_accepted(_: tuple[WalStep, ...]) -> bool:
    return True


class Executor:
    def __init__(
        self,
        manifest: RollbackManifest,
        journal: WalJournal,
        shell: DeviceShell,
        *,
        guard: Guard = _no_pause,
        canary_ok: CanaryCheck = _canary_accepted,
        notify: Callable[[str], None] = print,
    ) -> None:
        self._manifest = manifest
        self._journal = journal
        self._shell = shell
        self._guard = guard
        self._canary_ok = canary_ok
        self._notify = notify

    def check_supported(self) -> None:
        """До первой записи: каждое действие и каждая компенсация исполнимы."""
        kinds = {step.action.kind for step in self._manifest.steps}
        kinds |= {step.compensation.kind for step in self._manifest.steps}
        missing = sorted(kinds - SUPPORTED_KINDS)
        if missing:
            raise UnsupportedAction("исполнитель не выполняет действия: " + ", ".join(missing))

    def apply(self) -> RunResult:
        self.check_supported()
        states = self._journal.states
        started_rollback = sorted(seq for seq, st in states.items() if st in _ROLLBACK_STATES)
        if started_rollback:
            raise ExecutionError(
                f"По журналу уже идёт откат (шаги {started_rollback}). "
                "Запись не продолжается: допишите откат командой rollback."
            )
        canary = tuple(step for step in self._manifest.steps if step.canary)
        verified: list[int] = []
        for step in self._manifest.steps:
            state = self._journal.state(step.seq)
            if state is StepState.VERIFIED:
                continue
            if canary and not step.canary and state is StepState.PLANNED:
                if not self._canary_ok(canary):
                    compensated = self.rollback()
                    return RunResult(
                        "rolled_back",
                        tuple(verified),
                        reason="Оператор не подтвердил пробные шаги.",
                        compensated=compensated,
                    )
                canary = ()
            reason = self._guard()
            if reason is not None:
                return RunResult("paused", tuple(verified), reason=reason)
            self._notify(
                f"Шаг {step.seq}/{len(self._manifest.steps)}: {describe_action(step.action)}"
            )
            try:
                failure = self._run_step(step)
            except DeviceLost as exc:
                return RunResult(
                    "paused",
                    tuple(verified),
                    reason=f"Связь с машиной пропала: {exc}. Подключите машину и повторите.",
                )
            if failure is not None:
                self._notify(f"Шаг {step.seq} не прошёл: {failure}. Откатываю сделанное ...")
                compensated = self.rollback()
                return RunResult(
                    "rolled_back",
                    tuple(verified),
                    failed_step=step.seq,
                    reason=failure,
                    compensated=compensated,
                )
            verified.append(step.seq)
        return RunResult("applied", tuple(verified))

    def _run_step(self, step: WalStep) -> str | None:
        journal = self._journal
        state = journal.state(step.seq)
        if state is StepState.PLANNED:
            journal.append(step.seq, StepState.INTENT_LOGGED)
            state = StepState.INTENT_LOGGED
        if state is StepState.INTENT_LOGGED:
            journal.append(step.seq, StepState.APPLYING)
            state = StepState.APPLYING
        try:
            if state is StepState.APPLYING:
                apply_action(self._shell, step.action)
                journal.append(step.seq, StepState.APPLIED)
            mismatch = verify_action(self._shell, step.action)
        except DeviceLost:
            raise
        except ActionError as exc:
            journal.append(step.seq, StepState.FAILED, detail=str(exc))
            return str(exc)
        if mismatch is not None:
            journal.append(step.seq, StepState.FAILED, detail=mismatch)
            return mismatch
        journal.append(step.seq, StepState.VERIFIED)
        return None

    def rollback(self) -> tuple[int, ...]:
        """Компенсирует начатые шаги в обратном порядке. Повторный запуск дописывает откат."""
        self.check_supported()
        compensated: list[int] = []
        for step in self._manifest.rollback_plan(self._journal.states):
            self._notify(f"Откат шага {step.seq}: {describe_action(step.compensation)}")
            self._journal.append(step.seq, StepState.COMPENSATING)
            try:
                apply_action(self._shell, step.compensation)
                mismatch = verify_action(self._shell, step.compensation)
            except DeviceLost as exc:
                raise ExecutionError(
                    f"Связь с машиной пропала на откате шага {step.seq}: {exc}. "
                    "Подключите машину и повторите откат."
                ) from exc
            except ActionError as exc:
                raise ExecutionError(f"Откат шага {step.seq} не выполнен: {exc}") from exc
            if mismatch is not None:
                raise ExecutionError(f"Откат шага {step.seq} не подтвердился: {mismatch}")
            self._journal.append(step.seq, StepState.COMPENSATED)
            compensated.append(step.seq)
        return tuple(compensated)
