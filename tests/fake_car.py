"""Машина для тестов записи: отвечает на команды adb shell, как магнитола AAOS.

Хранит настройки и состояние пакетов по пользователям, ведёт список команд и
умеет ломаться: ошибка команды, пропажа связи после N команд, запись, которую
машина молча не применила (так ведут себя сервисы производителя, возвращающие
свои значения).
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass, field

from bz3x_studio.twin.runner import CommandResult
from tests.conftest import FINGERPRINT


@dataclass
class PackageState:
    installed: bool = True
    hidden: bool = False


@dataclass
class FakeCar:
    serial: str = "HU0001"
    fingerprint: str = FINGERPRINT
    current_user: int = 11
    settings: dict[tuple[str, int | None, str], str] = field(default_factory=dict)
    packages: dict[str, dict[int, PackageState]] = field(default_factory=dict)
    log: list[tuple[str, ...]] = field(default_factory=list)
    # Префикс команды через пробел -> stderr: команда завершится с кодом 255.
    fail: dict[str, str] = field(default_factory=dict)
    # Команды, которые отвечают успехом, но состояние не меняют.
    ignore: set[str] = field(default_factory=set)
    # Связь пропадает перед командой с этим номером (с нуля).
    lose_link_at: int | None = None
    link_lost: bool = False

    def install(self, package: str, *users: int, hidden: bool = False) -> None:
        self.packages[package] = {user: PackageState(hidden=hidden) for user in users}

    def writes(self) -> list[tuple[str, ...]]:
        return [cmd for cmd in self.log if cmd[0] == "pm" or "put" in cmd or "delete" in cmd]

    def __call__(self, args: Sequence[str]) -> CommandResult:
        argv = tuple(args)
        if self.lose_link_at is not None and len(self.log) >= self.lose_link_at:
            self.link_lost = True
        if self.link_lost:
            return CommandResult(argv, 1, "", f"error: device '{self.serial}' not found")
        self.log.append(argv)
        joined = " ".join(argv)
        for prefix, stderr in self.fail.items():
            if joined.startswith(prefix):
                return CommandResult(argv, 255, "", stderr)
        if any(joined.startswith(prefix) for prefix in self.ignore):
            return CommandResult(argv, 0, "", "")
        return self._answer(argv)

    def _ok(self, argv: tuple[str, ...], stdout: str = "") -> CommandResult:
        return CommandResult(argv, 0, stdout, "")

    def _answer(self, argv: tuple[str, ...]) -> CommandResult:
        head = argv[0]
        if head == "getprop":
            props = {"ro.serialno": self.serial, "ro.build.fingerprint": self.fingerprint}
            return self._ok(argv, props.get(argv[1], "") + "\n")
        if argv[:2] == ("am", "get-current-user"):
            return self._ok(argv, f"{self.current_user}\n")
        if head == "settings":
            return self._settings(argv)
        if head == "pm" and argv[1] in {"hide", "unhide"}:
            return self._hide(argv)
        if argv[:2] == ("dumpsys", "package"):
            return self._dumpsys(argv)
        return CommandResult(argv, 127, "", f"/system/bin/sh: {head}: inaccessible or not found")

    def _settings(self, argv: tuple[str, ...]) -> CommandResult:
        rest = list(argv[1:])
        user: int | None = None
        if rest[0] == "--user":
            user = int(rest[1])
            rest = rest[2:]
        verb, namespace, key = rest[:3]
        slot = (namespace, user, key)
        if verb == "get":
            return self._ok(argv, self.settings.get(slot, "null") + "\n")
        if verb == "put":
            self.settings[slot] = rest[3]
            return self._ok(argv)
        if verb == "delete":
            existed = self.settings.pop(slot, None) is not None
            return self._ok(argv, f"Deleted {int(existed)} rows\n")
        return CommandResult(argv, 255, "", f"Invalid command: {verb}")

    def _hide(self, argv: tuple[str, ...]) -> CommandResult:
        verb, _, user_text, package = argv[1:5]
        state = self.packages.get(package, {}).get(int(user_text))
        if state is None:
            return CommandResult(argv, 255, "", f"Error: Unknown package: {package}")
        state.hidden = verb == "hide"
        return self._ok(argv, f"Package {package} new hidden state: {str(state.hidden).lower()}\n")

    def _dumpsys(self, argv: tuple[str, ...]) -> CommandResult:
        package = argv[2]
        users = self.packages.get(package)
        if users is None:
            return self._ok(argv, "Dexopt state:\n  Unable to find package: " + package + "\n")
        lines = ["Packages:", f"  Package [{package}] (4f2a1c0):", "    userId=10123"]
        for user, state in sorted(users.items()):
            lines.append(
                f"    User {user}: ceDataInode=4242 installed={str(state.installed).lower()} "
                f"hidden={str(state.hidden).lower()} suspended=false distractionFlags=0 "
                "stopped=false notLaunched=false enabled=0 instant=false virtual=false"
            )
        return self._ok(argv, "\n".join(lines) + "\n")
