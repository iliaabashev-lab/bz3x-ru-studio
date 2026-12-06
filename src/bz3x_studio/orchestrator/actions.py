"""Действия журнала отката как команды adb shell и их проверка на машине.

Каждое действие идемпотентно: повтор после обрыва даёт то же состояние. Проверка
читает состояние заново и возвращает расхождение словами, а не исключением: так
исполнитель пишет его в журнал и запускает откат.

Пропажа связи (кабель выдернут, машина уснула) отделена от ошибки команды: после
неё запись ставится на паузу и продолжается с того же шага, а не откатывается.
"""

from __future__ import annotations

import re
import subprocess
from collections.abc import Callable, Sequence
from dataclasses import dataclass

from bz3x_studio.contracts.rollback_manifest import (
    Action,
    PackageSetHidden,
    SettingNamespace,
    SettingPut,
    SettingRestore,
)
from bz3x_studio.twin.runner import CommandResult

DeviceShell = Callable[[Sequence[str]], CommandResult]

# Виды действий, которые исполнитель умеет выполнять и проверять. Остальные виды
# из контракта добавляются вместе с модулями, которым они нужны (PLAN.md).
SUPPORTED_KINDS = frozenset({"setting_put", "setting_restore", "package_set_hidden"})

# Так adb сообщает, что устройства больше нет на связи.
_LINK_LOST = re.compile(
    r"error: (device .*not found|device offline|no devices/emulators found|closed|"
    r"protocol fault)",
    re.IGNORECASE,
)
_USER_LINE = re.compile(r"^\s*User (\d+): (.*)$", re.MULTILINE)
_FLAG = re.compile(r"\b(installed|hidden)=(true|false)\b")


class ActionError(RuntimeError):
    """Команда на машине завершилась ошибкой."""


class DeviceLost(ActionError):
    """Связь с машиной пропала: шаг продолжается после переподключения."""


class UnsupportedAction(ActionError):
    """Действие есть в контракте, но этот исполнитель его не выполняет."""


def run_checked(shell: DeviceShell, *args: str) -> str:
    try:
        result = shell(args)
    except subprocess.TimeoutExpired as exc:
        raise DeviceLost(f"{' '.join(args)}: машина не ответила за {exc.timeout:.0f} с") from exc
    if result.returncode != 0:
        output = (result.stderr or result.stdout).strip()
        message = f"{' '.join(args)}: код {result.returncode}: {output or 'нет вывода'}"
        if _LINK_LOST.search(output):
            raise DeviceLost(message)
        raise ActionError(message)
    return result.stdout


def _settings(user_id: int | None, verb: str, namespace: SettingNamespace, key: str) -> list[str]:
    head = ["settings"] if user_id is None else ["settings", "--user", str(user_id)]
    return [*head, verb, namespace, key]


def read_setting(
    shell: DeviceShell, namespace: SettingNamespace, key: str, user_id: int | None
) -> str | None:
    """Значение настройки или None, если ключа нет (`settings get` печатает null)."""
    value = run_checked(shell, *_settings(user_id, "get", namespace, key)).rstrip("\r\n")
    return None if value == "null" else value


@dataclass(frozen=True, slots=True)
class PackageUserState:
    installed: bool
    hidden: bool


def parse_package_user_state(text: str, user_id: int) -> PackageUserState | None:
    """Строка `User N: ... installed=true hidden=false ...` из `dumpsys package <пакет>`.

    Первое вхождение: раздел обновлённого системного пакета идёт раньше раздела
    исходной версии из образа.
    """
    for match in _USER_LINE.finditer(text):
        if int(match.group(1)) != user_id:
            continue
        flags = dict(_FLAG.findall(match.group(2)))
        if "installed" in flags and "hidden" in flags:
            return PackageUserState(flags["installed"] == "true", flags["hidden"] == "true")
    return None


def read_package_user_state(
    shell: DeviceShell, package: str, user_id: int
) -> PackageUserState | None:
    return parse_package_user_state(run_checked(shell, "dumpsys", "package", package), user_id)


def unsupported(action: Action) -> UnsupportedAction:
    return UnsupportedAction(f"действие {action.kind} пока не выполняется исполнителем")


def apply_action(shell: DeviceShell, action: Action) -> None:
    match action:
        case SettingPut():
            run_checked(
                shell, *_settings(action.user_id, "put", action.namespace, action.key), action.value
            )
        case SettingRestore():
            if action.previous_value is None:
                run_checked(
                    shell, *_settings(action.user_id, "delete", action.namespace, action.key)
                )
            else:
                run_checked(
                    shell,
                    *_settings(action.user_id, "put", action.namespace, action.key),
                    action.previous_value,
                )
        case PackageSetHidden():
            verb = "hide" if action.hidden else "unhide"
            run_checked(shell, "pm", verb, "--user", str(action.user_id), action.package)
        case _:
            raise unsupported(action)


def verify_action(shell: DeviceShell, action: Action) -> str | None:
    """None, если машина в ожидаемом состоянии, иначе расхождение для журнала."""
    match action:
        case SettingPut() | SettingRestore():
            expected = action.value if isinstance(action, SettingPut) else action.previous_value
            actual = read_setting(shell, action.namespace, action.key, action.user_id)
            if actual == expected:
                return None
            return (
                f"настройка {action.namespace}/{action.key}: ожидалось {expected!r}, "
                f"в машине {actual!r}"
            )
        case PackageSetHidden():
            state = read_package_user_state(shell, action.package, action.user_id)
            if state is None or not state.installed:
                return f"{action.package} не установлен у пользователя {action.user_id}"
            if state.hidden == action.hidden:
                return None
            wanted = "скрыт" if action.hidden else "виден"
            return f"{action.package} должен быть {wanted}, а hidden={str(state.hidden).lower()}"
        case _:
            raise unsupported(action)


def describe_action(action: Action) -> str:
    """Шаг словами для оператора."""
    match action:
        case SettingPut():
            return f"настройка {action.namespace}/{action.key} = {action.value!r}"
        case SettingRestore():
            if action.previous_value is None:
                return f"удалить настройку {action.namespace}/{action.key}"
            return f"вернуть настройку {action.namespace}/{action.key} = {action.previous_value!r}"
        case PackageSetHidden():
            return f"{'скрыть' if action.hidden else 'показать'} приложение {action.package}"
        case _:
            return action.kind
