"""Проверка режима Production-Parity на запущенном двойнике.

Разбор вывода команд отделён от их запуска, поэтому разборщики проверяются
тестами на записанных образцах вывода без эмулятора.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field

from bz3x_studio.twin.profile import ParityMode, TwinProfile

SHELL_UID = 2000
AAOS_DEFAULT_DRIVER_ID = 10

_USERINFO = re.compile(r"UserInfo\{(\d+):([^:}]*):([0-9a-fA-F]+)\}(\s+running)?")
_CREATED = re.compile(r"created user id (\d+)")
_WM_SIZE = re.compile(r"Physical size:\s*(\d+)x(\d+)")
_WM_DENSITY = re.compile(r"Physical density:\s*(\d+)")
_SF_DISPLAY = re.compile(r"^Display \d+ \(HWC display \d+\)", re.MULTILINE)

# Пробы parity: команда adb shell. {driver} подставляется после определения водителя.
PARITY_PROBES: dict[str, tuple[str, ...]] = {
    "build_type": ("getprop", "ro.build.type"),
    "debuggable": ("getprop", "ro.debuggable"),
    "selinux": ("getenforce",),
    "shell_uid": ("id", "-u"),
    "su": ("sh", "-c", "command -v su || true"),
    "headless": ("getprop", "ro.fw.mu.headless_system_user"),
    "current_user": ("am", "get-current-user"),
    "users": ("pm", "list", "users"),
    "driver_packages": ("pm", "list", "packages", "--user", "{driver}"),
    "wm_size": ("wm", "size"),
    "wm_density": ("wm", "density"),
    "sf_displays": ("dumpsys", "SurfaceFlinger", "--display-id"),
}


@dataclass(frozen=True, slots=True)
class ParsedUser:
    user_id: int
    name: str
    flags_hex: str
    running: bool


def parse_user_list(text: str) -> list[ParsedUser]:
    return [
        ParsedUser(int(m.group(1)), m.group(2), m.group(3).lower(), m.group(4) is not None)
        for m in _USERINFO.finditer(text)
    ]


def parse_created_user(text: str) -> int:
    match = _CREATED.search(text)
    if match is None:
        raise ValueError(f"pm create-user не сообщил id пользователя: {text.strip()!r}")
    return int(match.group(1))


def parse_int(text: str) -> int:
    value = text.strip().splitlines()[-1].strip() if text.strip() else ""
    if not re.fullmatch(r"-?\d+", value):
        raise ValueError(f"ожидалось число, получено {text.strip()!r}")
    return int(value)


def parse_packages(text: str) -> set[str]:
    return {
        line.strip().removeprefix("package:")
        for line in text.splitlines()
        if line.strip().startswith("package:")
    }


def parse_wm_size(text: str) -> tuple[int, int]:
    match = _WM_SIZE.search(text)
    if match is None:
        raise ValueError(f"нет строки Physical size: {text.strip()!r}")
    return int(match.group(1)), int(match.group(2))


def parse_wm_density(text: str) -> int:
    match = _WM_DENSITY.search(text)
    if match is None:
        raise ValueError(f"нет строки Physical density: {text.strip()!r}")
    return int(match.group(1))


def count_sf_displays(text: str) -> int:
    return len(_SF_DISPLAY.findall(text))


@dataclass(frozen=True, slots=True)
class ParityFacts:
    build_type: str
    debuggable: str
    selinux: str
    shell_uid: int
    su_present: bool
    headless_system_user: bool
    current_user: int
    users: tuple[ParsedUser, ...]
    driver_packages: frozenset[str]
    center_size: tuple[int, int]
    center_density: int
    display_count: int


@dataclass(frozen=True, slots=True)
class ParityCheck:
    check_id: str
    ok: bool
    expected: str
    actual: str


@dataclass(frozen=True, slots=True)
class ParityReport:
    profile: str
    checks: tuple[ParityCheck, ...] = field(default_factory=tuple)

    @property
    def ok(self) -> bool:
        return all(check.ok for check in self.checks)


def evaluate(profile: TwinProfile, facts: ParityFacts) -> ParityReport:
    checks: list[ParityCheck] = []

    def check(check_id: str, ok: bool, expected: str, actual: object) -> None:
        checks.append(ParityCheck(check_id, ok, expected, str(actual)))

    user_build = profile.parity_mode is ParityMode.USER_BUILD
    expected_type = "user" if user_build else "userdebug"
    check("build_type", facts.build_type == expected_type, expected_type, facts.build_type)
    if user_build:
        check("debuggable", facts.debuggable == "0", "0", facts.debuggable)
        check("no_su_binary", not facts.su_present, "su отсутствует", facts.su_present)
    check("selinux_enforcing", facts.selinux == "Enforcing", "Enforcing", facts.selinux)
    check("shell_uid", facts.shell_uid == SHELL_UID, str(SHELL_UID), facts.shell_uid)
    check("headless_system_user", facts.headless_system_user, "true", facts.headless_system_user)
    user_ids = {user.user_id for user in facts.users}
    check(
        "driver_is_dynamic",
        facts.current_user not in (0, AAOS_DEFAULT_DRIVER_ID) and facts.current_user in user_ids,
        "активный водитель не 0 и не 10",
        facts.current_user,
    )
    driver = next((u for u in facts.users if u.user_id == facts.current_user), None)
    check(
        "driver_name",
        driver is not None and driver.name == profile.driver_user_name,
        profile.driver_user_name,
        driver.name if driver else "нет",
    )
    if profile.remove_gms_for_driver:
        present = sorted(set(profile.gms_packages) & facts.driver_packages)
        check("gms_absent_for_driver", not present, "нет пакетов GMS", present or "нет")
    center = profile.displays[0]
    check(
        "center_display",
        facts.center_size == (center.width_px, center.height_px)
        and facts.center_density == center.density_dpi,
        f"{center.width_px}x{center.height_px}@{center.density_dpi}",
        f"{facts.center_size[0]}x{facts.center_size[1]}@{facts.center_density}",
    )
    check(
        "display_count",
        facts.display_count == len(profile.displays),
        str(len(profile.displays)),
        facts.display_count,
    )
    return ParityReport(profile=profile.name, checks=tuple(checks))
