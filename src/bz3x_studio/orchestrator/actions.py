"""Действия журнала отката как команды adb и их проверка на машине.

Каждое действие идемпотентно: повтор после обрыва даёт то же состояние. Проверка
читает состояние заново и возвращает расхождение словами, а не исключением: так
исполнитель пишет его в журнал и решает, откатывать или пропускать шаг.

Ошибки делятся на три вида. Пропажа связи (кабель выдернут, машина уснула,
команда не ответила за отведённое время) ставит запись на паузу. Отказ прав
(SecurityException на серийной сборке) у необязательного шага ведёт к пропуску,
если состояние в машине не изменилось. Остальное считается сбоем.

Разборщики вывода терпят лишние поля, другой порядок и пустой ответ: формат
`dumpsys` отличается между Android 11 и 14 и у прошивок производителей.
"""

from __future__ import annotations

import contextlib
import hashlib
import json
import os
import re
import subprocess
import time
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

from bz3x_studio.contracts.rollback_manifest import (
    Action,
    AppConfigure,
    AppForceStop,
    AppLaunch,
    AppOpSet,
    DeviceIdleWhitelist,
    InstallPackage,
    NotificationListenerSet,
    PackageSetEnabled,
    PackageSetHidden,
    PermissionGrant,
    PermissionRevoke,
    SettingNamespace,
    SettingPut,
    SettingRestore,
    UninstallPackage,
    expand_component,
)
from bz3x_studio.redact import redact, register_secret
from bz3x_studio.twin.runner import CommandResult

DeviceShell = Callable[[Sequence[str]], CommandResult]


class Device(Protocol):
    """Машина для записи: обычная команда, долгая команда, заливка файла."""

    def __call__(self, args: Sequence[str]) -> CommandResult: ...

    def run_long(self, args: Sequence[str], timeout_s: float) -> CommandResult: ...

    def push(self, local: Path, remote: str, timeout_s: float) -> CommandResult: ...


# Временные файлы программы на машине. Папка удаляется целиком в конце сессии.
TMP_DIR = "/data/local/tmp/bz3x"
# Номера открытых сессий pm install-create (файл на ноутбуке рядом с арендой питания).
# Обрыв между install-create и commit оставляет сессию с копией APK в /data/app;
# следующая сессия записи закрывает её по этому журналу.
SESSION_LEDGER = "install-sessions.json"
# Заливка: худший случай USB 2.0 с плохим кабелем, 2 МБ/с, плюс запас на старт.
PUSH_BASE_TIMEOUT_S = 60.0
PUSH_BYTES_PER_S = 2 * 1024**2
INSTALL_COMMIT_TIMEOUT_S = 600.0
LAUNCH_TIMEOUT_S = 90.0

SUPPORTED_KINDS = frozenset(
    {
        "setting_put",
        "setting_restore",
        "package_set_hidden",
        "package_set_enabled",
        "permission_grant",
        "permission_revoke",
        "appop_set",
        "deviceidle_whitelist",
        "notification_listener",
        "app_launch",
        "app_configure",
        "app_force_stop",
        "install_package",
        "uninstall_package",
    }
)

ENABLED_CODES: dict[str, int] = {"default": 0, "enabled": 1, "disabled_user": 3}
_ENABLED_VERBS = {"default": "default-state", "enabled": "enable", "disabled_user": "disable-user"}

# Так adb сообщает, что устройства больше нет на связи. Старые версии пишут «error: …»,
# platform-tools 3x пишут «adb: device offline»: обе формы значат обрыв, а не сбой шага.
_LINK_LOST = re.compile(
    r"(?:error|adb): (device .*not found|device offline|no devices/emulators found|closed|"
    r"protocol fault)|connection reset|device still authorizing|device unauthorized",
    re.IGNORECASE,
)
_PERMISSION = re.compile(
    r"SecurityException|Permission Denial|Neither user \d+ nor current process has|"
    r"not allowed to|requires .*permission|Operation not permitted|Permission denied|"
    r"is not a changeable permission type|not a runtime permission",
    re.IGNORECASE,
)
# Команды pm/cmd/am иногда завершаются с кодом 0, но пишут об отказе в вывод.
_FAILURE_MARK = re.compile(
    r"^\s*(Failure\b|Error:|Error type|Exception occurred|java\.lang\.\w*(Exception|Error)|"
    r"Security exception|Unknown command|Bad argument)",
    re.MULTILINE,
)
_USER_LINE = re.compile(r"^(\s*)User (\d+): (.*)$", re.MULTILINE)
_USER_FLAG = re.compile(r"\b(installed|hidden|stopped|enabled|notLaunched)=(\w+)")
_VERSION_CODE = re.compile(r"\bversionCode=(\d+)")
_PERMISSION_STATE = re.compile(r"([A-Za-z][\w.]*): granted=(true|false)")
_SESSION = re.compile(r"\[(\d+)\]")
_SHA256 = re.compile(r"\b([0-9a-f]{64})\b")
_DISPLAY_SECTION = re.compile(r"^\s*Display #(\d+)", re.MULTILINE)


class ActionError(RuntimeError):
    """Команда на машине завершилась ошибкой."""


class DeviceLost(ActionError):
    """Связь с машиной пропала: шаг продолжается после переподключения."""


class PermissionDenied(ActionError):
    """Серийная сборка не пускает shell к этой команде."""


class CorruptTransfer(ActionError):
    """Файл на машине не совпал по SHA-256 с оффлайн-репозиторием."""


class UnsupportedAction(ActionError):
    """Действие есть в контракте, но этот исполнитель его не выполняет."""


def classify(message: str) -> ActionError:
    if _LINK_LOST.search(message):
        return DeviceLost(message)
    if _PERMISSION.search(message):
        return PermissionDenied(message)
    return ActionError(message)


def _check(result: CommandResult, args: Sequence[str], *, write: bool) -> str:
    output = (result.stderr + "\n" + result.stdout).strip()
    command = " ".join(args)
    if result.returncode != 0:
        raise classify(f"{command}: код {result.returncode}: {output or 'нет вывода'}")
    if write and _FAILURE_MARK.search(output):
        raise classify(f"{command}: {output}")
    return result.stdout


def run_checked(shell: DeviceShell, *args: str, write: bool = False) -> str:
    """Команда adb shell. write=True: вывод проверяется на отказ при коде 0."""
    try:
        result = shell(args)
    except subprocess.TimeoutExpired as exc:
        raise DeviceLost(f"{' '.join(args)}: машина не ответила за {exc.timeout:.0f} с") from exc
    return _check(result, args, write=write)


def run_long_checked(device: Device, args: Sequence[str], timeout_s: float) -> str:
    try:
        result = device.run_long(args, timeout_s)
    except subprocess.TimeoutExpired as exc:
        raise DeviceLost(f"{' '.join(args)}: машина не ответила за {exc.timeout:.0f} с") from exc
    return _check(result, args, write=True)


def push_timeout(size_bytes: int) -> float:
    return PUSH_BASE_TIMEOUT_S + size_bytes / PUSH_BYTES_PER_S


def push_checked(device: Device, local: Path, remote: str) -> None:
    size = local.stat().st_size
    try:
        result = device.push(local, remote, push_timeout(size))
    except subprocess.TimeoutExpired as exc:
        raise DeviceLost(f"заливка {local.name}: нет ответа за {exc.timeout:.0f} с") from exc
    _check(result, ["push", local.name, remote], write=False)


# --- разбор вывода ------------------------------------------------------------------


@dataclass(frozen=True, slots=True)
class PackageUserState:
    installed: bool
    hidden: bool
    enabled: int | None = None
    stopped: bool | None = None


def _user_blocks(text: str) -> list[tuple[int, int, str]]:
    """(user_id, отступ, текст блока до следующей строки User или конца раздела)."""
    matches = list(_USER_LINE.finditer(text))
    blocks: list[tuple[int, int, str]] = []
    for index, match in enumerate(matches):
        indent = len(match.group(1))
        end = len(text)
        if index + 1 < len(matches):
            end = matches[index + 1].start()
        body = text[match.start() : end]
        lines = body.splitlines()
        kept = [lines[0]]
        for line in lines[1:]:
            stripped = line.lstrip()
            if stripped and len(line) - len(stripped) <= indent:
                break
            kept.append(line)
        blocks.append((int(match.group(2)), indent, "\n".join(kept)))
    return blocks


def parse_package_user_state(text: str, user_id: int) -> PackageUserState | None:
    """Строка `User N: ... installed=true hidden=false ...` из `dumpsys package <пакет>`.

    Первое вхождение: раздел обновлённого системного пакета идёт раньше раздела
    исходной версии из образа.
    """
    for match in _USER_LINE.finditer(text):
        if int(match.group(2)) != user_id:
            continue
        flags = dict(_USER_FLAG.findall(match.group(3)))
        if "installed" not in flags:
            continue
        enabled = flags.get("enabled")
        stopped = flags.get("stopped")
        return PackageUserState(
            installed=flags["installed"] == "true",
            hidden=flags.get("hidden") == "true",
            enabled=int(enabled) if enabled is not None and enabled.isdigit() else None,
            stopped=None if stopped is None else stopped == "true",
        )
    return None


def package_known(text: str, package: str) -> bool:
    return f"Package [{package}]" in text


def parse_version_code(text: str) -> int | None:
    match = _VERSION_CODE.search(text)
    return int(match.group(1)) if match else None


def parse_permissions(text: str, user_id: int) -> dict[str, bool]:
    """Разрешения пакета для пользователя: установочные (общие) и runtime этого пользователя."""
    first_user = _USER_LINE.search(text)
    head = text[: first_user.start()] if first_user else text
    result = {name: value == "true" for name, value in _PERMISSION_STATE.findall(head)}
    for block_user, _indent, body in _user_blocks(text):
        if block_user == user_id:
            for name, value in _PERMISSION_STATE.findall(body):
                result[name] = value == "true"
            break
    return result


def parse_appop_mode(text: str, op: str) -> str:
    """Режим операции пакета из `appops get`; нет строки: режим по умолчанию."""
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("Uid mode:"):
            continue
        match = re.match(rf"^{re.escape(op)}: (\w+)", stripped)
        if match:
            return match.group(1)
    return "default"


def parse_deviceidle(text: str) -> dict[str, set[str]]:
    """`cmd deviceidle whitelist`: пакет -> виды записей (system, system-excidle, user)."""
    found: dict[str, set[str]] = {}
    for line in text.splitlines():
        parts = [part.strip() for part in line.split(",")]
        if len(parts) >= 2 and parts[0] in {"system", "system-excidle", "user"}:
            found.setdefault(parts[1], set()).add(parts[0])
    return found


def parse_session_id(text: str) -> int:
    match = _SESSION.search(text)
    if match is None:
        raise ActionError(f"pm install-create не вернул номер сессии: {text.strip()!r}")
    return int(match.group(1))


def parse_sha256(text: str) -> str | None:
    match = _SHA256.search(text.lower())
    return match.group(1) if match else None


def parse_pm_paths(text: str) -> list[str]:
    return [
        line.strip().removeprefix("package:")
        for line in text.splitlines()
        if line.strip().startswith("package:")
    ]


def parse_listeners(value: str | None) -> set[str]:
    if not value:
        return set()
    return {expand_component(item) for item in value.split(":") if "/" in item}


def activity_displays(text: str, component: str) -> set[int]:
    """Номера дисплеев, в разделах которых `dumpsys activity activities` упоминает компонент."""
    full = expand_component(component)
    package, cls = full.split("/", 1)
    short = f"{package}/{cls.removeprefix(package)}"
    sections = list(_DISPLAY_SECTION.finditer(text))
    displays: set[int] = set()
    for index, match in enumerate(sections):
        end = sections[index + 1].start() if index + 1 < len(sections) else len(text)
        body = text[match.end() : end]
        if full in body or short in body:
            displays.add(int(match.group(1)))
    return displays


# --- чтение состояния -------------------------------------------------------------------


def _settings(user_id: int | None, verb: str, namespace: SettingNamespace, key: str) -> list[str]:
    head = ["settings"] if user_id is None else ["settings", "--user", str(user_id)]
    return [*head, verb, namespace, key]


def read_setting(
    shell: DeviceShell, namespace: SettingNamespace, key: str, user_id: int | None
) -> str | None:
    """Значение настройки или None, если ключа нет (`settings get` печатает null)."""
    value = run_checked(shell, *_settings(user_id, "get", namespace, key)).rstrip("\r\n")
    return None if value == "null" else value


def read_package_dump(shell: DeviceShell, package: str) -> str:
    return run_checked(shell, "dumpsys", "package", package)


def read_package_user_state(
    shell: DeviceShell, package: str, user_id: int
) -> PackageUserState | None:
    return parse_package_user_state(read_package_dump(shell, package), user_id)


def read_appop(shell: DeviceShell, package: str, op: str, user_id: int) -> str:
    output = run_checked(shell, "appops", "get", "--user", str(user_id), package, op)
    return parse_appop_mode(output, op)


def read_deviceidle(shell: DeviceShell) -> dict[str, set[str]]:
    return parse_deviceidle(run_checked(shell, "cmd", "deviceidle", "whitelist"))


def read_listeners(shell: DeviceShell, user_id: int) -> set[str]:
    return parse_listeners(read_setting(shell, "secure", "enabled_notification_listeners", user_id))


def remote_sha256(shell: DeviceShell, path: str) -> str | None:
    return parse_sha256(run_checked(shell, "sha256sum", path))


# --- выполнение ---------------------------------------------------------------------------

AssetResolver = Callable[[str], Path]
Heartbeat = Callable[[], None]
# Имя секрета -> значение из папки переноса или None, если файла нет.
SecretResolver = Callable[[str], str | None]


def _no_assets(sha256: str) -> Path:
    raise ActionError(f"файла с SHA-256 {sha256[:12]}… нет в оффлайн-репозитории")


def _no_secrets(name: str) -> str | None:
    return None


def _no_heartbeat() -> None:
    return None


def read_sessions(path: Path) -> list[int]:
    """Сессии установки, открытые и ещё не закрытые commit или abandon."""
    if not path.is_file():
        return []
    data = json.loads(path.read_text(encoding="utf-8"))
    return [int(item) for item in data.get("sessions", [])]


def _write_sessions(path: Path, sessions: Sequence[int]) -> None:
    if not sessions:
        path.unlink(missing_ok=True)
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8") as handle:
        handle.write(json.dumps({"sessions": list(sessions)}) + "\n")
        handle.flush()
        os.fsync(handle.fileno())
    temporary.replace(path)


def remember_session(path: Path | None, session: int) -> None:
    if path is not None:
        _write_sessions(path, [*read_sessions(path), session])


def forget_session(path: Path | None, session: int) -> None:
    if path is not None:
        _write_sessions(path, [item for item in read_sessions(path) if item != session])


@dataclass(frozen=True, slots=True)
class ActionContext:
    """Машина, файлы оффлайн-репозитория по SHA-256 и проверка питания перед долгой операцией.

    sessions_file: журнал открытых сессий установки (SESSION_LEDGER) или None.
    """

    device: Device
    assets: AssetResolver = _no_assets
    heartbeat: Heartbeat = _no_heartbeat
    sessions_file: Path | None = None
    secrets: SecretResolver = _no_secrets


def unsupported(action: Action) -> UnsupportedAction:
    return UnsupportedAction(f"действие {action.kind} этим исполнителем не выполняется")


def apply_action(ctx: ActionContext, action: Action) -> None:
    shell = ctx.device
    match action:
        case SettingPut():
            args = _settings(action.user_id, "put", action.namespace, action.key)
            run_checked(shell, *args, action.value, write=True)
        case SettingRestore():
            if action.previous_value is None:
                args = _settings(action.user_id, "delete", action.namespace, action.key)
                run_checked(shell, *args, write=True)
            else:
                args = _settings(action.user_id, "put", action.namespace, action.key)
                run_checked(shell, *args, action.previous_value, write=True)
        case PackageSetHidden():
            verb = "hide" if action.hidden else "unhide"
            run_checked(
                shell, "pm", verb, "--user", str(action.user_id), action.package, write=True
            )
        case PackageSetEnabled():
            verb = _ENABLED_VERBS[action.state]
            run_checked(
                shell, "pm", verb, "--user", str(action.user_id), action.package, write=True
            )
        case PermissionGrant() | PermissionRevoke():
            verb = "grant" if isinstance(action, PermissionGrant) else "revoke"
            user = str(action.user_id)
            run_checked(
                shell, "pm", verb, "--user", user, action.package, action.permission, write=True
            )
        case AppOpSet():
            user = str(action.user_id)
            run_checked(
                shell,
                "appops",
                "set",
                "--user",
                user,
                action.package,
                action.op,
                action.mode,
                write=True,
            )
            _persist_appops(shell)
        case DeviceIdleWhitelist():
            sign = "+" if action.present else "-"
            run_checked(shell, "cmd", "deviceidle", "whitelist", sign + action.package, write=True)
        case NotificationListenerSet():
            verb = "allow_listener" if action.allowed else "disallow_listener"
            component = expand_component(action.component)
            run_checked(
                shell, "cmd", "notification", verb, component, str(action.user_id), write=True
            )
        case AppLaunch():
            args = ["am", "start", "-W", "--user", str(action.user_id)]
            if action.display_id is not None:
                args += ["--display", str(action.display_id)]
            ctx.heartbeat()
            run_long_checked(ctx.device, [*args, "-n", action.component], LAUNCH_TIMEOUT_S)
        case AppConfigure():
            _configure(ctx, action)
        case AppForceStop():
            user = str(action.user_id)
            run_checked(shell, "am", "force-stop", "--user", user, action.package, write=True)
        case InstallPackage():
            _install(ctx, action)
        case UninstallPackage():
            state = read_package_user_state(shell, action.package, action.user_id)
            if state is None or not state.installed:
                return
            run_checked(
                shell, "pm", "uninstall", "--user", str(action.user_id), action.package, write=True
            )
        case _:
            raise unsupported(action)


def _persist_appops(shell: DeviceShell) -> None:
    """Сохранить режимы appops на диск сразу.

    Android пишет appops на диск с задержкой до 30 минут: adb reboot и пропавшее питание
    такие изменения теряют (двойник AAOS 11, 08.12.2026: после перезагрузки режимы стали
    default). Если прошивка не знает write-settings, режим всё равно сверяется после
    перезагрузки и попадает в отчёт.
    """
    try:
        run_checked(shell, "appops", "write-settings")
    except DeviceLost:
        raise
    except ActionError:
        return


CONFIG_POLLS = 10
CONFIG_POLL_S = 0.5
_sleep = time.sleep


def config_marker(package: str, user_id: int) -> str:
    """Файл, в который приложение ассистента пишет SHA-256 полученного ключа облака."""
    return f"/storage/emulated/{user_id}/Android/data/{package}/files/token.sha256"


STATUS_RECEIVER = ".StatusReceiver"
_BROADCAST_DATA = re.compile(r'Broadcast completed: result=-?\d+, data="([^"]*)"')
_SHA256_HEX = re.compile(r"[0-9a-f]{64}")


def read_app_status(shell: DeviceShell, package: str, user_id: int) -> dict[str, str]:
    """Ответ приложения на am broadcast: Той присылает «sha=…;mic=1;overlay=1;carui=1».

    Android 11 не даёт shell читать папку приложения у водителя (второй пользователь, двойник
    AAOS 11, 08.12.2026), и отметка ключа в папке недоступна. Приёмник открыт только отправителю
    с правом DUMP, как у adb shell. Флаг 32 (FLAG_INCLUDE_STOPPED_PACKAGES) будит остановленное
    приложение. Нет приёмника или приложения: пустой ответ, а не ошибка.
    """
    try:
        output = run_checked(
            shell,
            "am",
            "broadcast",
            "--user",
            str(user_id),
            "-f",
            "32",
            "-n",
            f"{package}/{STATUS_RECEIVER}",
        )
    except DeviceLost:
        raise
    except ActionError:
        return {}
    match = _BROADCAST_DATA.search(output)
    if match is None:
        return {}
    pairs = (part.split("=", 1) for part in match.group(1).split(";") if "=" in part)
    return {key.strip(): value.strip() for key, value in pairs}


def read_config_marker(shell: DeviceShell, package: str, user_id: int) -> str | None:
    """SHA-256 ключа, уже полученного приложением; None, если узнать нельзя.

    Сначала файл в папке приложения, потом ответ самого приложения (read_app_status).
    """
    try:
        value = run_checked(shell, "cat", config_marker(package, user_id)).strip().lower()
    except DeviceLost:
        raise
    except ActionError:
        value = ""
    if _SHA256_HEX.fullmatch(value):
        return value
    value = read_app_status(shell, package, user_id).get("sha", "").lower()
    return value if _SHA256_HEX.fullmatch(value) else None


def _configure(ctx: ActionContext, action: AppConfigure) -> None:
    value = ctx.secrets(action.secret)
    if value is None:
        raise CorruptTransfer(f"в папке переноса нет секрета {action.secret}")
    if hashlib.sha256(value.encode()).hexdigest() != action.secret_sha256:
        raise CorruptTransfer(f"секрет {action.secret} в папке переноса изменился после плана")
    register_secret(value)
    args = ["am", "start", "-W", "--user", str(action.user_id), "-n", action.component]
    ctx.heartbeat()
    try:
        run_long_checked(
            ctx.device, [*args, "--es", "token", value, "--ez", "quiet", "true"], LAUNCH_TIMEOUT_S
        )
    except ActionError as exc:
        raise type(exc)(redact(str(exc))) from None
    # Уже открытый экран получает ключ в onNewIntent чуть позже, чем am start -W вернётся.
    for _ in range(CONFIG_POLLS):
        marker = read_config_marker(ctx.device, action.package, action.user_id)
        if marker == action.secret_sha256:
            return
        _sleep(CONFIG_POLL_S)


def _install(ctx: ActionContext, action: InstallPackage) -> None:
    shell = ctx.device
    user = str(action.user_id)
    dump = read_package_dump(shell, action.package)
    if package_known(dump, action.package):
        version = parse_version_code(dump)
        if version != action.version_code:
            raise ActionError(
                f"в машине уже стоит {action.package} версии {version}, а план ставит "
                f"{action.version_code}: паспорт устарел, снимите его заново"
            )
        state = parse_package_user_state(dump, action.user_id)
        if state is not None and state.installed:
            return
        ctx.heartbeat()
        run_long_checked(
            ctx.device, ["pm", "install-existing", "--user", user, action.package], 120
        )
        return
    if action.method == "existing":
        raise ActionError(f"{action.package} нет в машине, а план берёт его из машины")
    files = [(sha, ctx.assets(sha)) for sha in action.apk_sha256]
    total = sum(path.stat().st_size for _sha, path in files)
    run_checked(shell, "mkdir", "-p", TMP_DIR, write=True)
    remotes: list[str] = []
    try:
        for sha, path in files:
            ctx.heartbeat()
            remote = f"{TMP_DIR}/{sha[:16]}.apk"
            remotes.append(remote)
            push_checked(ctx.device, path, remote)
            on_car = remote_sha256(shell, remote)
            if on_car != sha:
                raise CorruptTransfer(
                    f"{path.name}: на машине SHA-256 {on_car or 'не прочитан'}, ожидался {sha}. "
                    "Файл повреждён при передаче: проверьте кабель USB."
                )
        created = run_checked(
            shell, "pm", "install-create", "--user", user, "-S", str(total), write=True
        )
        session_id = parse_session_id(created)
        remember_session(ctx.sessions_file, session_id)
        session = str(session_id)
        try:
            for index, ((sha, path), remote) in enumerate(zip(files, remotes, strict=True)):
                ctx.heartbeat()
                size = str(path.stat().st_size)
                name = f"{index:02d}_{sha[:12]}.apk"
                args = ["pm", "install-write", "-S", size, session, name, remote]
                run_long_checked(ctx.device, args, push_timeout(int(size)))
            ctx.heartbeat()
            run_long_checked(
                ctx.device, ["pm", "install-commit", session], INSTALL_COMMIT_TIMEOUT_S
            )
        except ActionError:
            # Причина сбоя уже в исключении, которое уходит выше. Если abandon не
            # прошёл (связь пропала), номер остаётся в журнале сессий и сессию закроет
            # следующая сессия записи.
            with contextlib.suppress(ActionError):
                run_checked(shell, "pm", "install-abandon", session, write=True)
                forget_session(ctx.sessions_file, session_id)
            raise
        forget_session(ctx.sessions_file, session_id)
    finally:
        # Если связь пропала, папка TMP_DIR удаляется целиком в конце сессии.
        for remote in remotes:
            with contextlib.suppress(ActionError):
                run_checked(shell, "rm", "-f", remote, write=True)


def verify_action(ctx: ActionContext, action: Action) -> str | None:
    """None, если машина в ожидаемом состоянии, иначе расхождение для журнала."""
    shell = ctx.device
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
        case PackageSetEnabled():
            state = read_package_user_state(shell, action.package, action.user_id)
            if state is None or not state.installed:
                return f"{action.package} не установлен у пользователя {action.user_id}"
            expected_code = ENABLED_CODES[action.state]
            if state.enabled == expected_code:
                return None
            return f"{action.package}: enabled={state.enabled}, ожидалось {expected_code}"
        case PermissionGrant() | PermissionRevoke():
            granted = parse_permissions(read_package_dump(shell, action.package), action.user_id)
            want = isinstance(action, PermissionGrant)
            if granted.get(action.permission, False) == want:
                return None
            word = "не выдано" if want else "не отозвано"
            return f"{action.package}: разрешение {action.permission} {word}"
        case AppOpSet():
            mode = read_appop(shell, action.package, action.op, action.user_id)
            if mode == action.mode:
                return None
            return f"{action.package}: {action.op}={mode}, ожидалось {action.mode}"
        case DeviceIdleWhitelist():
            kinds = read_deviceidle(shell).get(action.package, set())
            if ("user" in kinds) == action.present:
                return None
            return f"{action.package}: запись в белом списке энергосбережения не совпала"
        case NotificationListenerSet():
            listeners = read_listeners(shell, action.user_id)
            if (expand_component(action.component) in listeners) == action.allowed:
                return None
            return f"{action.component}: доступ к уведомлениям не совпал с планом"
        case AppLaunch():
            state = read_package_user_state(shell, action.package, action.user_id)
            if state is None or not state.installed:
                return f"{action.package} не установлен у пользователя {action.user_id}"
            if state.stopped is not False:
                return f"{action.package} не запустился (stopped={state.stopped})"
            if action.display_id is not None:
                dump = run_checked(shell, "dumpsys", "activity", "activities")
                if action.display_id not in activity_displays(dump, action.component):
                    return f"{action.component} не открылся на дисплее {action.display_id}"
            return None
        case AppConfigure():
            # Машина может не дать shell читать папку приложения: тогда проверка не делается.
            got = read_config_marker(shell, action.package, action.user_id)
            if got is None or got == action.secret_sha256:
                return None
            return f"{action.package}: ключ облака не принят"
        case AppForceStop():
            # Остановка ничего не пишет на диск, проверять нечего. Пока у приложения включена
            # служба спецвозможностей или доступ к уведомлениям, Android сразу поднимает его
            # снова (двойник AAOS 11, 08.12.2026: откат вставал на «не остановлен»).
            return None
        case InstallPackage():
            return _verify_install(shell, action)
        case UninstallPackage():
            state = read_package_user_state(shell, action.package, action.user_id)
            if state is None or not state.installed:
                return None
            return f"{action.package} всё ещё установлен у пользователя {action.user_id}"
        case _:
            raise unsupported(action)


def _verify_install(shell: DeviceShell, action: InstallPackage) -> str | None:
    dump = read_package_dump(shell, action.package)
    state = parse_package_user_state(dump, action.user_id)
    if state is None or not state.installed:
        return f"{action.package} не установлен у пользователя {action.user_id}"
    version = parse_version_code(dump)
    if version != action.version_code:
        return f"{action.package}: версия {version}, ожидалась {action.version_code}"
    output = run_checked(shell, "pm", "path", "--user", str(action.user_id), action.package)
    paths = parse_pm_paths(output)
    on_car = {remote_sha256(shell, path) for path in paths}
    if on_car != set(action.apk_sha256):
        return f"{action.package}: файлы приложения в машине не совпали с оффлайн-репозиторием"
    return None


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
        case PackageSetEnabled():
            words = {
                "disabled_user": "отключить для водителя",
                "enabled": "включить",
                "default": "вернуть заводское состояние",
            }
            return f"{words[action.state]} приложение {action.package}"
        case PermissionGrant():
            return f"выдать {action.package} разрешение {action.permission}"
        case PermissionRevoke():
            return f"отозвать у {action.package} разрешение {action.permission}"
        case AppOpSet():
            return f"{action.package}: {action.op} = {action.mode}"
        case DeviceIdleWhitelist():
            if action.present:
                return f"добавить {action.package} в белый список энергосбережения"
            return f"убрать {action.package} из белого списка энергосбережения"
        case NotificationListenerSet():
            verb = "разрешить" if action.allowed else "запретить"
            return f"{verb} доступ к уведомлениям {action.component}"
        case AppLaunch():
            where = f" на дисплее {action.display_id}" if action.display_id is not None else ""
            return f"запустить {action.component}{where}"
        case AppConfigure():
            return f"передать ключ облака приложению {action.package}"
        case AppForceStop():
            return f"остановить {action.package}"
        case InstallPackage():
            how = (
                "из машины" if action.method == "existing" else f"файлов: {len(action.apk_sha256)}"
            )
            return f"установить {action.package} версии {action.version_code} ({how})"
        case UninstallPackage():
            return f"удалить {action.package} у пользователя {action.user_id}"
        case _:
            return action.kind
