"""Поддельная магнитола для тестов: отвечает на команды adb shell, как AAOS.

Два готовых профиля:
* FakeCar.android11(): SA8155P (msmnile_gvmq), Android 11 / API 30, сборка
  user/release-keys, водитель user 10, приборку рисует QNX (у Android один экран);
* FakeCar.android14(): двойник AAOS 14 / API 34, водитель user 10, приборка
  отдельным дисплеем Android.
FakeCar() без профиля оставлен для старых тестов: паспорт из tests.conftest.

Вывод команд повторяет форматы AOSP 11 и 14 (dumpsys display, car_service, VHAL
и т. д.). Записанный с настоящей машины вывод сюда не попадал: см. PLAN.md,
раздел «Что на этом ПК не проверить».

Поломки: fail (код 255 и stderr), fail_stdout (код 0, отказ в выводе, как у pm
в Android 11), ignore (успех без изменения), timeout (subprocess.TimeoutExpired),
lose_link_at (связь пропадает перед N-й командой), corrupt_push (файл портится
при передаче), restart() (процесс перезапускается).
"""

from __future__ import annotations

import base64
import hashlib
import json
import re
import subprocess
from collections.abc import Callable, Iterator, Sequence
from dataclasses import dataclass, field
from pathlib import Path

from bz3x_studio.apps.apk import ApkError, read_apk_data
from bz3x_studio.apps.catalog import ASSISTANT_PACKAGE
from bz3x_studio.twin.runner import CommandResult
from tests.conftest import FINGERPRINT, NOW
from tests.font_kit import tiny_font

GIB = 1024**3
LOCALE_KEY = "system_locales"

SHELL_PERMISSIONS = frozenset(
    {
        "android.permission.WRITE_SECURE_SETTINGS",
        "android.permission.MANAGE_USERS",
        "android.permission.CHANGE_COMPONENT_ENABLED_STATE",
        "android.permission.INSTALL_PACKAGES",
        "android.permission.DELETE_PACKAGES",
        "android.permission.GRANT_RUNTIME_PERMISSIONS",
        "android.permission.REVOKE_RUNTIME_PERMISSIONS",
        "android.permission.MANAGE_APP_OPS_MODES",
        "android.permission.DEVICE_POWER",
        "android.permission.INTERACT_ACROSS_USERS_FULL",
        "android.permission.DUMP",
    }
)
PM_COMMANDS = (
    "path",
    "list",
    "install",
    "install-create",
    "install-write",
    "install-commit",
    "install-abandon",
    "install-existing",
    "uninstall",
    "enable",
    "disable-user",
    "default-state",
    "hide",
    "unhide",
    "grant",
    "revoke",
)
CMD_SERVICES = (
    "activity",
    "alarm",
    "appops",
    "audio",
    "car_service",
    "deviceidle",
    "display",
    "notification",
    "overlay",
    "package",
    "power",
    "role",
    "settings",
    "wifi",
)


def fake_apk(
    package: str,
    version_code: int,
    *,
    split: str | None = None,
    permissions: Sequence[str] = (),
    size: int = 4096,
) -> bytes:
    """Содержимое «APK» для поддельной машины: JSON с данными пакета и заполнитель."""
    meta = {
        "package": package,
        "version_code": version_code,
        "split": split,
        "permissions": list(permissions),
    }
    head = b"FAKEAPK\n" + json.dumps(meta).encode("utf-8") + b"\n"
    return head + b"\0" * max(0, size - len(head))


def _apk_meta(data: bytes) -> dict[str, object] | None:
    """Данные пакета: из заполнителя fake_apk или из настоящего APK (ZIP с манифестом AXML)."""
    if data.startswith(b"PK"):
        try:
            info = read_apk_data(data)
        except ApkError:
            return None
        return {
            "package": info.package,
            "version_code": info.version_code,
            "split": info.split,
            "permissions": list(info.permissions),
        }
    if not data.startswith(b"FAKEAPK\n"):
        return None
    line = data.split(b"\n", 2)[1]
    meta: dict[str, object] = json.loads(line)
    return meta


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def lost_message(argv: tuple[str, ...], serial: str) -> str:
    """Что пишет настоящий adb.exe 37 на Windows, когда устройства нет (сняты 15.12.2026)."""
    if argv[:1] == ("pull",) or argv[:1] == ("push",):
        return f"adb: error: failed to get feature set: device '{serial}' not found"
    if argv[:1] in {("reboot",), ("wait-for-device",)}:
        return f"error: device '{serial}' not found"
    return f"adb.exe: device '{serial}' not found"


@dataclass
class PackageState:
    installed: bool = True
    hidden: bool = False
    enabled: int = 0
    stopped: bool = False
    # SHA-256 ключа облака, который приложение ассистента получило (am start --es token).
    token_sha: str | None = None
    granted: dict[str, bool] = field(default_factory=dict)
    appops: dict[str, str] = field(default_factory=dict)


@dataclass
class FakePackage:
    """Пакет: состояние по пользователям (car.packages[pkg][user]) и файлы APK."""

    name: str
    version_code: int = 1
    system: bool = False
    installer: str | None = None
    apks: list[bytes] = field(default_factory=list)
    permissions: tuple[str, ...] = ()
    users: dict[int, PackageState] = field(default_factory=dict)
    uid: int = 10123

    def __getitem__(self, user: int) -> PackageState:
        return self.users[user]

    def __contains__(self, user: object) -> bool:
        return user in self.users

    def __iter__(self) -> Iterator[int]:
        return iter(self.users)

    def get(self, user: int) -> PackageState | None:
        return self.users.get(user)

    def items(self) -> list[tuple[int, PackageState]]:
        return sorted(self.users.items())


@dataclass
class FakeDisplay:
    display_id: int
    name: str
    kind: str
    width: int
    height: int
    density: int
    dpi: float
    flags: tuple[str, ...] = ()
    owner: str | None = None


@dataclass
class FakeUser:
    user_id: int
    name: str
    flags_hex: str
    running: bool = True
    # Пароль Android у профиля: am switch-user открывает экран блокировки (RUNNING_LOCKED).
    credential: bool = False


def _default_users() -> list[FakeUser]:
    return [FakeUser(0, "System", "813"), FakeUser(11, "Driver", "412")]


def _default_displays() -> list[FakeDisplay]:
    return [
        FakeDisplay(0, "Built-in Screen", "INTERNAL", 2560, 1440, 200, 201.2, ("FLAG_SECURE",)),
        FakeDisplay(2, "Cluster", "INTERNAL", 1920, 720, 160, 218.2, ("FLAG_PRIVATE",)),
    ]


@dataclass
class FakeCar:
    serial: str = "HU0001"
    fingerprint: str = FINGERPRINT
    sdk: int = 33
    current_user: int = 11
    users: list[FakeUser] = field(default_factory=_default_users)
    props: dict[str, str] = field(default_factory=dict)
    settings: dict[tuple[str, int | None, str], str] = field(default_factory=dict)
    packages: dict[str, FakePackage] = field(default_factory=dict)
    # Режимы appops, ещё не записанные на диск: (состояние пакета, op, прежний режим).
    appops_unsaved: list[tuple[PackageState, str, str | None]] = field(default_factory=list)
    displays: list[FakeDisplay] = field(default_factory=_default_displays)
    # Дисплей -> тип по CarOccupantZoneManager (1 MAIN, 2 INSTRUMENT_CLUSTER).
    zones: dict[int, int] = field(default_factory=lambda: {0: 1, 2: 2})
    shell_permissions: frozenset[str] = SHELL_PERMISSIONS
    pm_commands: tuple[str, ...] = PM_COMMANDS
    cmd_services: tuple[str, ...] = CMD_SERVICES
    features: tuple[str, ...] = (
        "android.hardware.wifi",
        "android.hardware.location.gps",
        "android.hardware.type.automotive",
    )
    data_total_kib: int = 64 * 1024**2
    data_free_kib: int = 20 * 1024**2
    wakefulness: str = "Awake"
    cpms_state: str = "ON"
    gear: int = 4
    speed: float = 0.0
    ignition: int = 4
    parking_brake: bool = True
    vin: str | None = None
    vhal_readable: bool = True
    has_sha256sum: bool = True
    # Есть ли /system/bin/app_process64 (на arm64 всегда есть; выключают для проверки отказа).
    has_app_process64: bool = True
    # Магнитола отклоняет и программную установку (createSession бросает SecurityException):
    # помощник печатает FAILURE code=2, установка не проходит, язык и прочее работают.
    install_disabled: bool = False
    # Ограничения профиля (dumpsys user): пользователь -> ключи no_* (гость, no_install_apps).
    user_restrictions: dict[int, set[str]] = field(default_factory=dict)
    processes: dict[str, int] = field(default_factory=dict)
    deviceidle: dict[str, set[str]] = field(default_factory=dict)
    roles: dict[tuple[int, str], list[str]] = field(default_factory=dict)
    launcher: str = "com.android.car.carlauncher/.CarLauncher"
    activities: dict[int, list[str]] = field(default_factory=dict)
    # Русский в прошивке: True/False — таблица строк прочитана, None — настроек bZ3X нет.
    stock_russian: bool | None = None
    # Буфер crash сейчас и тот, что появится после перезагрузки с русским языком.
    crash_log: str = ""
    crash_after_boot: str = ""
    fonts: tuple[str, ...] = ("Roboto-Regular.ttf", "NotoSansCJK-Regular.ttc", "DroidSans.ttf")
    # Содержимое файлов шрифтов: по умолчанию Roboto с полной кириллицей.
    font_files: dict[str, bytes] = field(
        default_factory=lambda: {"Roboto-Regular.ttf": tiny_font()}
    )
    # Наложения RRO: имя -> включено (cmd overlay list / enable / disable / dump state).
    overlays: dict[str, bool] = field(
        default_factory=lambda: {"com.android.systemui.auto_generated_rro_vendor__": True}
    )
    # Печатает ли cmd overlay dump поле state отдельно (иначе программа читает list).
    overlay_dump_state: bool = True
    # Есть ли у shell `cmd alarm set-timezone` (право SET_TIME_ZONE).
    timezone_command: bool = True
    # Клавиатуры водителя (ime list -s).
    imes: tuple[str, ...] = ("com.android.inputmethod.latin/.LatinIME",)
    # Приложение ассистента версии 9 с приёмником ConfigReceiver; False: версия 8.
    config_receiver: bool = True
    focus_owners: tuple[str, ...] = ()
    recording: tuple[str, ...] = ()
    files: dict[str, bytes] = field(default_factory=dict)
    # Android 11: shell не читает /storage/emulated/<водитель>/Android/data (двойник AAOS 11).
    app_data_locked: bool = False
    sessions: dict[int, dict[str, object]] = field(default_factory=dict)
    log: list[tuple[str, ...]] = field(default_factory=list)
    # Префикс команды через пробел -> stderr: команда завершится с кодом 255.
    fail: dict[str, str] = field(default_factory=dict)
    # Префикс -> текст отказа в stdout при коде 0 (так отвечает pm в Android 11).
    fail_stdout: dict[str, str] = field(default_factory=dict)
    # Команды, которые отвечают успехом, но состояние не меняют.
    ignore: set[str] = field(default_factory=set)
    # Команды, на которые машина не отвечает: subprocess.TimeoutExpired.
    timeout: set[str] = field(default_factory=set)
    # Связь пропадает перед командой с этим номером (с нуля).
    lose_link_at: int | None = None
    # Связь пропадает перед первой командой с этим префиксом.
    lose_link_before: str | None = None
    link_lost: bool = False
    # Имена локальных файлов, которые портятся при передаче.
    corrupt_push: set[str] = field(default_factory=set)
    # Обратная дорога кабеля портит файлы (тест кабеля автопилота: push → pull → SHA-256).
    corrupt_pull: bool = False
    # Программа машины через пару опросов возвращает прежний профиль после am switch-user.
    revert_switch: bool = False
    # Система машины молча игнорирует am switch-user; переключает только cmd car_service.
    am_switch_ignored: bool = False
    # После перезагрузки машина без входа в аккаунт открывает новый гостевой профиль.
    boot_guest: bool = False
    # dumpsys lock_settings не читается: есть ли пароль у профиля, не понять.
    lock_settings_dump: bool = True
    _revert: tuple[int, int] | None = None
    # Префикс -> событие в машине перед первой такой командой (сон, перезагрузка,
    # падение процесса). Срабатывает один раз; за одну команду не больше одного.
    hooks: list[tuple[str, Callable[[FakeCar], None]]] = field(default_factory=list)
    # Пускает ли система shell запускать экраны на закрытом дисплее (FLAG_PRIVATE).
    private_display_launch: bool = False
    boots: int = 0
    # Время машины в секундах: идёт, только когда программа ждёт (SLEEP). Android пишет
    # разрешения и белый список энергосбережения на диск с задержкой, а adb reboot теряет
    # то, что записано меньше чем за flush_delay_s до перезагрузки (двойник AAOS 11).
    elapsed: float = 0.0
    flush_delay_s: float = 10.0
    unflushed: list[tuple[float, Callable[[], None]]] = field(default_factory=list)
    # Языки в работающей конфигурации (am get-config). None: сразу из настроек.
    # Строка: как на настоящей магнитоле, новые языки видны только после перезагрузки.
    config_locale: str | None = None
    next_session: int = 1000
    clock: int = int(NOW.timestamp())

    def __post_init__(self) -> None:
        if not self.processes:
            self.processes = {
                "system_server": 1100,
                "com.android.systemui": 1200,
                "surfaceflinger": 600,
                "com.android.car": 1300,
                self.launcher.split("/")[0]: 1400,
            }
        # Списки настроек загруженного Android пустыми не бывают.
        self.settings.setdefault(("global", None, "device_provisioned"), "1")
        for user in self.users:
            self.settings.setdefault(("system", user.user_id, "screen_brightness"), "102")
            self.settings.setdefault(("secure", user.user_id, "user_setup_complete"), "1")

    # --- профили -----------------------------------------------------------------

    @classmethod
    def android11(cls, **changes: object) -> FakeCar:
        """SA8155P msmnile_gvmq, Android 11 / API 30, user/release-keys, приборка в QNX."""
        car = cls(
            serial="8155GVM0A1B2C3",
            fingerprint=(
                "GAC/msmnile_gvmq/msmnile_gvmq:11/RKQ1.210420.001/S502.20250101:user/release-keys"
            ),
            sdk=30,
            current_user=10,
            users=[FakeUser(0, "System", "813"), FakeUser(10, "Driver", "412")],
            displays=[FakeDisplay(0, "Built-in Screen", "INTERNAL", 2560, 1440, 200, 201.2)],
            zones={0: 1},
            vin=None,
            launcher="com.gac.launcher/.MainActivity",
            # Водитель здесь второй пользователь: его папку Android/data shell не читает.
            app_data_locked=True,
        )
        car.props.update(
            {
                "ro.product.model": "EG10",
                "ro.board.platform": "msmnile",
                "ro.build.display.id": "msmnile_gvmq-user 11 RKQ1.210420.001 S502 release-keys",
                "ro.build.version.release": "11",
                "ro.build.version.security_patch": "2024-12-05",
                "ro.build.date.utc": "1735689600",
                "ro.build.ab_update": "true",
                "ro.boot.slot_suffix": "_a",
                "ro.boot.verifiedbootstate": "green",
                "ro.boot.flash.locked": "1",
                "ro.boot.veritymode": "enforcing",
                "ro.fw.mu.headless_system_user": "true",
            }
        )
        car.settings[("system", 10, LOCALE_KEY)] = "zh-CN"
        # Фреймворк Android есть в любой машине, и имя у него без точки.
        car.add_package("android", 10, 0, system=True, version_code=30)
        car.add_package("com.gac.launcher", 10, 0, system=True)
        car.add_package("com.gac.media", 10, 0, system=True, version_code=3)
        car.add_package("com.android.car.media", 10, 0, system=True, version_code=30)
        car.add_package("com.example.music", 10, 0, system=True, version_code=7)
        car.add_package("com.gac.voice", 10, 0, system=True)
        car.deviceidle = {"com.android.car": {"system"}, "com.gac.voice": {"system"}}
        car.roles[(10, "android.app.role.ASSISTANT")] = ["com.gac.voice"]
        car.focus_owners = ("com.gac.media",)
        for name, value in changes.items():
            setattr(car, name, value)
        return car

    @classmethod
    def android14(cls, **changes: object) -> FakeCar:
        """Двойник AAOS 14 / API 34, user/release-keys, приборка дисплеем Android."""
        car = cls(
            serial="TWIN14X0001",
            fingerprint=(
                "google/sdk_gcar_arm64/emulator_car64_arm64:14/UAA1.250512.001/17031044:"
                "user/release-keys"
            ),
            sdk=34,
            current_user=10,
            users=[FakeUser(0, "Driver", "813"), FakeUser(10, "Driver", "412")],
            displays=[
                FakeDisplay(0, "Built-in Screen", "INTERNAL", 1920, 1080, 160, 160.0),
                FakeDisplay(
                    2, "Built-in Screen", "INTERNAL", 528, 792, 160, 160.0, ("FLAG_PRIVATE",)
                ),
            ],
            zones={0: 1, 2: 2},
            vin="1GCARVIN123456789",
        )
        car.props.update(
            {
                "ro.product.model": "Car on arm64 emulator",
                "ro.build.display.id": "sdk_gcar_arm64-user 14 UAA1.250512.001 release-keys",
                "ro.build.version.release": "14",
                "ro.build.version.security_patch": "2025-05-05",
                "ro.build.date.utc": "1747000000",
                "ro.build.ab_update": "false",
                "ro.boot.verifiedbootstate": "green",
                "ro.boot.vbmeta.device_state": "locked",
                "ro.fw.mu.headless_system_user": "true",
            }
        )
        car.settings[("system", 10, LOCALE_KEY)] = "en-US"
        car.add_package("android", 10, 0, system=True, version_code=34)
        car.add_package("com.android.car.media", 10, 0, system=True, version_code=34)
        car.add_package("com.example.music", 10, 0, system=True, version_code=7)
        car.add_package("com.google.android.carassistant", 10, 0, system=True)
        car.deviceidle = {"com.android.car": {"system"}}
        car.roles[(10, "android.app.role.ASSISTANT")] = ["com.google.android.carassistant"]
        for name, value in changes.items():
            setattr(car, name, value)
        return car

    # --- подготовка и осмотр ------------------------------------------------------

    def add_package(
        self,
        package: str,
        *users: int,
        system: bool = False,
        version_code: int = 1,
        hidden: bool = False,
        apks: Sequence[bytes] = (),
        permissions: Sequence[str] = (),
    ) -> FakePackage:
        item = FakePackage(
            package,
            version_code=version_code,
            system=system,
            apks=list(apks) or [fake_apk(package, version_code, permissions=permissions)],
            permissions=tuple(permissions),
            users={user: PackageState(hidden=hidden) for user in users},
            uid=10000 + 100 + len(self.packages),
        )
        self.packages[package] = item
        return item

    def install(self, package: str, *users: int, hidden: bool = False) -> None:
        """Старое имя для тестов модуля 1: пакет у пользователей, по умолчанию виден."""
        self.add_package(package, *users, hidden=hidden)

    def reboot(self) -> CommandResult:
        """Обычная перезагрузка: экраны закрыты, процессы с новыми pid, настройки на месте."""
        argv = ("reboot",)
        lost = self._link(argv)
        if lost is not None:
            return lost
        self.log.append(argv)
        self.boots += 1
        self.crash_log = self.crash_after_boot if self.locale() != "zh-CN" else ""
        for state, op, before in reversed(self.appops_unsaved):
            if before is None:
                state.appops.pop(op, None)
            else:
                state.appops[op] = before
        self.appops_unsaved.clear()
        for written, undo in reversed(self.unflushed):
            if self.elapsed - written < self.flush_delay_s:
                undo()
        self.unflushed.clear()
        if self.config_locale is not None:
            self.config_locale = self.locale() or "en-US"
        self.activities.clear()
        self.processes = {name: pid + 10_000 for name, pid in self.processes.items()}
        self.wakefulness = "Awake"
        if self.boot_guest:
            self.current_user = self.add_guest()
        return self._ok(argv)

    def add_guest(self) -> int:
        """Новый гость (GUEST | EPHEMERAL | INITIALIZED) на экране, как после входа без аккаунта."""
        guest = max(user.user_id for user in self.users) + 1
        self.users.append(FakeUser(guest, "Guest", "114"))
        self.current_user = guest
        return guest

    def sleep(self, seconds: float) -> None:
        """Программа ждёт: у машины идёт время, отложенные записи ложатся на диск."""
        self.elapsed += seconds

    def _restore_deviceidle(self, package: str, kinds: set[str]) -> None:
        if kinds:
            self.deviceidle[package] = set(kinds)
        else:
            self.deviceidle.pop(package, None)

    def _remember(self, undo: Callable[[], None]) -> None:
        self.unflushed.append((self.elapsed, undo))

    def wait_for_device(self, timeout_s: float) -> CommandResult:
        argv = ("wait-for-device",)
        lost = self._link(argv)
        if lost is not None:
            return lost
        self.log.append(argv)
        return self._ok(argv)

    def restart(self, process: str) -> None:
        self.processes[process] = self.processes.get(process, 5000) + 1000

    def writes(self) -> list[tuple[str, ...]]:
        """Команды, которые меняют машину (чтение сюда не попадает)."""
        return [command for command in self.log if _is_write(command)]

    def locale(self, user: int | None = None) -> str | None:
        return self.settings.get(
            ("system", self.current_user if user is None else user, LOCALE_KEY)
        )

    # --- канал (Device) ----------------------------------------------------------

    def __call__(self, args: Sequence[str]) -> CommandResult:
        return self._run(tuple(args), long=False)

    def run_long(self, args: Sequence[str], timeout_s: float) -> CommandResult:
        return self._run(tuple(args), long=True, timeout_s=timeout_s)

    def push(self, local: Path, remote: str, timeout_s: float) -> CommandResult:
        argv = ("push", local.name, remote)
        lost = self._link(argv)
        if lost is not None:
            return lost
        self.log.append(argv)
        joined = " ".join(argv)
        if any(joined.startswith(prefix) for prefix in self.timeout):
            raise subprocess.TimeoutExpired(list(argv), timeout_s)
        data = local.read_bytes()
        if local.name in self.corrupt_push:
            data = data[:-1] + bytes([data[-1] ^ 0xFF]) if data else b"x"
        self.files[remote] = data
        return CommandResult(argv, 0, f"{local}: 1 file pushed, 0 skipped.\n", "")

    def pull(self, remote: str, local: Path, timeout_s: float = 60.0) -> CommandResult:
        argv = ("pull", remote, local.name)
        lost = self._link(argv)
        if lost is not None:
            return lost
        self.log.append(argv)
        data = self.files.get(remote)
        if data is None:
            return CommandResult(
                argv, 1, "", f"adb: error: failed to stat remote object '{remote}': No such file\n"
            )
        if self.corrupt_pull and data:
            data = bytes([data[0] ^ 0x01]) + data[1:]
        target = local / remote.rsplit("/", 1)[-1] if local.is_dir() else local
        target.write_bytes(data)
        return CommandResult(argv, 0, f"{remote}: 1 file pulled, 0 skipped.\n", "")

    def _link(self, argv: tuple[str, ...]) -> CommandResult | None:
        joined = " ".join(argv)
        for index, (prefix, event) in enumerate(self.hooks):
            if joined.startswith(prefix):
                del self.hooks[index]
                event(self)
                break
        if self.lose_link_at is not None and len(self.log) >= self.lose_link_at:
            self.link_lost = True
        if self.lose_link_before is not None and " ".join(argv).startswith(self.lose_link_before):
            self.link_lost = True
        if self.link_lost:
            return CommandResult(argv, 1, "", lost_message(argv, self.serial))
        return None

    def _run(self, argv: tuple[str, ...], *, long: bool, timeout_s: float = 60) -> CommandResult:
        lost = self._link(argv)
        if lost is not None:
            return lost
        self.log.append(argv)
        joined = " ".join(argv)
        if any(joined.startswith(prefix) for prefix in self.timeout):
            raise subprocess.TimeoutExpired(list(argv), timeout_s)
        for prefix, stderr in self.fail.items():
            if joined.startswith(prefix):
                return CommandResult(argv, 255, "", stderr)
        for prefix, stdout in self.fail_stdout.items():
            if joined.startswith(prefix):
                return CommandResult(argv, 0, stdout, "")
        if any(joined.startswith(prefix) for prefix in self.ignore):
            return CommandResult(argv, 0, "Success\n", "")
        return self._answer(argv)

    # --- ответы ------------------------------------------------------------------

    def _ok(self, argv: tuple[str, ...], stdout: str = "") -> CommandResult:
        return CommandResult(argv, 0, stdout, "")

    def _err(self, argv: tuple[str, ...], stderr: str, code: int = 255) -> CommandResult:
        return CommandResult(argv, code, "", stderr)

    def _answer(self, argv: tuple[str, ...]) -> CommandResult:
        head = argv[0]
        handlers = {
            "getprop": self._getprop,
            "id": lambda a: self._ok(
                a,
                "uid=2000(shell) gid=2000(shell) groups=2000(shell),1007(log) "
                "context=u:r:shell:s0\n",
            ),
            "getenforce": lambda a: self._ok(a, "Enforcing\n"),
            "settings": self._settings,
            "pm": self._pm,
            "am": self._am,
            "dumpsys": self._dumpsys,
            "cmd": self._cmd,
            "appops": self._appops,
            "wm": lambda a: self._ok(a, f"Physical density: {self.displays[0].density}\n"),
            "df": self._df,
            "service": self._service_list,
            "sha256sum": self._sha256sum,
            "which": lambda a: CommandResult(a, 1, "", ""),
            "ls": self._ls,
            "env": self._env,
            "date": lambda a: self._ok(a, f"{self.clock}\n"),
            "sh": self._sh,
            "pidof": self._pidof,
            "svc": self._svc,
            "mkdir": lambda a: self._ok(a),
            "rm": self._rm,
            "cat": self._cat,
            "stat": self._stat,
            "base64": self._base64,
            "mv": self._mv,
            "cp": self._cp,
            "sync": lambda a: self._ok(a),
            "ime": self._ime,
            "logcat": self._logcat,
        }
        handler = handlers.get(head)
        if handler is None:
            return self._err(argv, f"/system/bin/sh: {head}: inaccessible or not found", 127)
        return handler(argv)

    def _logcat(self, argv: tuple[str, ...]) -> CommandResult:
        """Буфер crash; журнал Тоя (-s Toy) у этой машины не читается."""
        if argv[1:] == ("-b", "crash", "-d"):
            return self._ok(argv, self.crash_log)
        return self._err(argv, "logcat: Permission denied", 1)

    def _sh(self, argv: tuple[str, ...]) -> CommandResult:
        """sh -c из Фазы 0: число строк с китайским и русским в штатных настройках."""
        if "resources.arsc" not in argv[-1] or self.stock_russian is None:
            return self._err(argv, "", 3)
        return CommandResult(
            argv, 0 if self.stock_russian else 1, f"900\n{int(self.stock_russian)}\n", ""
        )

    def _all_props(self) -> dict[str, str]:
        build_id, incremental = self.fingerprint.split(":")[1].split("/")[1:3]
        build_type, tags = self.fingerprint.split(":")[2].split("/")
        props = {
            "ro.serialno": self.serial,
            "ro.build.fingerprint": self.fingerprint,
            "ro.build.id": build_id,
            "ro.build.version.incremental": incremental,
            "ro.build.type": build_type,
            "ro.build.tags": tags,
            "ro.build.version.sdk": str(self.sdk),
            "ro.build.version.release": self.fingerprint.split(":")[1].split("/")[0],
            "ro.build.display.id": f"{build_id} {tags}",
            "ro.build.date.utc": "1735689600",
            "ro.debuggable": "0",
            "ro.build.ab_update": "false",
            "ro.product.cpu.abilist": "arm64-v8a,armeabi-v7a,armeabi",
            "sys.boot_completed": "1",
            "persist.sys.timezone": "Asia/Shanghai",
        }
        props.update(self.props)
        return props

    def _getprop(self, argv: tuple[str, ...]) -> CommandResult:
        props = self._all_props()
        if len(argv) > 1:
            return self._ok(argv, props.get(argv[1], "") + "\n")
        return self._ok(
            argv, "".join(f"[{key}]: [{value}]\n" for key, value in sorted(props.items()))
        )

    def _df(self, argv: tuple[str, ...]) -> CommandResult:
        used = self.data_total_kib - self.data_free_kib
        return self._ok(
            argv,
            "Filesystem       1K-blocks     Used Available Use% Mounted on\n"
            f"/dev/block/dm-5 {self.data_total_kib} {used} {self.data_free_kib}  30% /data\n",
        )

    def _service_list(self, argv: tuple[str, ...]) -> CommandResult:
        lines = ["Found 4 services:"]
        names = ["package: [android.content.pm.IPackageManager]"]
        if "car_service" in self.cmd_services:
            names.insert(0, "car_service: [android.car.ICar]")
        names.append("vendor.gac.vehicle@1.0::IVehicleExt/default: []")
        names.append("activity: [android.app.IActivityManager]")
        lines += [f"{index}\t{name}" for index, name in enumerate(names)]
        return self._ok(argv, "\n".join(lines) + "\n")

    def _sha256sum(self, argv: tuple[str, ...]) -> CommandResult:
        if not self.has_sha256sum:
            return self._err(argv, "/system/bin/sh: sha256sum: inaccessible or not found", 127)
        path = argv[1]
        if path == "/system/bin/sh":
            return self._ok(argv, f"{sha256(b'sh')}  {path}\n")
        data = self.files.get(path)
        if data is None:
            data = self._apk_by_path(path)
        if data is None:
            return self._err(argv, f"sha256sum: {path}: No such file or directory", 1)
        return self._ok(argv, f"{sha256(data)}  {path}\n")

    def _apk_by_path(self, path: str) -> bytes | None:
        for package in self.packages.values():
            for index, data in enumerate(package.apks):
                if path == self._apk_path(package, index):
                    return data
        return None

    @staticmethod
    def _apk_path(package: FakePackage, index: int) -> str:
        name = "base.apk" if index == 0 else f"split_{index}.apk"
        return f"/data/app/~~x/{package.name}-y/{name}"

    def _cat(self, argv: tuple[str, ...]) -> CommandResult:
        if argv[1] == "/proc/sys/kernel/random/boot_id":
            return self._ok(argv, self.boot_id() + "\n")
        locked = re.match(r"/storage/emulated/(\d+)/Android/data/", argv[1])
        if self.app_data_locked and locked and locked.group(1) != "0":
            return self._err(argv, f"cat: {argv[1]}: Permission denied", 1)
        data = self.files.get(argv[1])
        if data is None:
            return self._err(argv, f"cat: {argv[1]}: No such file or directory", 1)
        return self._ok(argv, data.decode())

    def _pidof(self, argv: tuple[str, ...]) -> CommandResult:
        pid = self.processes.get(argv[1])
        if pid is None:
            pids = [self._app_pid(argv[1], user) for user in self._app_running(argv[1])]
            if not pids:
                return CommandResult(argv, 1, "", "")
            return self._ok(argv, " ".join(map(str, pids)) + "\n")
        return self._ok(argv, f"{pid}\n") if pid else CommandResult(argv, 1, "", "")

    def _app_running(self, package: str) -> list[int]:
        """Пользователи, у которых процесс приложения жив: установлено и не остановлено."""
        item = self.packages.get(package)
        if item is None or item.system:
            return []
        return [user for user, state in item.items() if state.installed and not state.stopped]

    def _app_pid(self, package: str, user: int) -> int:
        return 20_000 + (self.packages[package].uid % 1000) * 10 + user + self.boots * 1000

    def _file_or_font(self, path: str) -> bytes | None:
        name = path.rsplit("/", 1)[-1]
        if path.startswith("/system/fonts/") and name in self.font_files:
            return self.font_files[name]
        return self.files.get(path)

    def _stat(self, argv: tuple[str, ...]) -> CommandResult:
        data = self._file_or_font(argv[-1])
        if data is None:
            return self._err(argv, f"stat: {argv[-1]}: No such file or directory", 1)
        return self._ok(argv, f"{len(data)}\n")

    def _base64(self, argv: tuple[str, ...]) -> CommandResult:
        data = self._file_or_font(argv[-1])
        if data is None:
            return self._err(argv, f"base64: {argv[-1]}: No such file or directory", 1)
        encoded = base64.b64encode(data).decode()
        lines = [encoded[index : index + 76] for index in range(0, len(encoded), 76)]
        return self._ok(argv, "\n".join(lines) + "\n")

    def _mv(self, argv: tuple[str, ...]) -> CommandResult:
        source, target = [arg for arg in argv[1:] if not arg.startswith("-")]
        if source not in self.files:
            return self._err(argv, f"mv: {source}: No such file or directory", 1)
        self.files[target] = self.files.pop(source)
        return self._ok(argv)

    def _cp(self, argv: tuple[str, ...]) -> CommandResult:
        source, target = [arg for arg in argv[1:] if not arg.startswith("-")]
        if source not in self.files:
            return self._err(argv, f"cp: {source}: No such file or directory", 1)
        self.files[target] = self.files[source]
        return self._ok(argv)

    def _ime(self, argv: tuple[str, ...]) -> CommandResult:
        if argv[1] != "list":
            return self._err(argv, f"Unknown command: {argv[1]}")
        return self._ok(argv, "".join(f"{item}\n" for item in self.imes))

    def boot_id(self) -> str:
        return f"{self.boots:08x}-0000-4000-8000-{self.serial.encode().hex()[:12]:0>12}"

    def _svc(self, argv: tuple[str, ...]) -> CommandResult:
        if argv[1:3] != ("power", "stayon"):
            return self._err(argv, f"Unknown command: {' '.join(argv[1:])}")
        value = {"true": "7", "false": "0", "usb": "2", "ac": "1", "wireless": "4"}[argv[3]]
        self.settings[("global", None, "stay_on_while_plugged_in")] = value
        return self._ok(argv)

    def _rm(self, argv: tuple[str, ...]) -> CommandResult:
        target = argv[-1]
        for path in [
            p for p in self.files if p == target or p.startswith(target.rstrip("/") + "/")
        ]:
            del self.files[path]
        return self._ok(argv)

    def _ls(self, argv: tuple[str, ...]) -> CommandResult:
        target = argv[-1]
        if target.rstrip("/") == "/system/fonts":
            return self._ok(argv, "\n".join(self.fonts) + "\n")
        if target == "/system/bin/app_process64":
            if self.has_app_process64:
                return self._ok(argv, target + "\n")
            return self._err(argv, f"ls: {target}: No such file or directory", 1)
        if target in self.files or self._file_or_font(target) is not None:
            return self._ok(argv, target + "\n")
        return self._err(argv, f"ls: {target}: No such file or directory", 1)

    # --- settings ------------------------------------------------------------------

    def _settings(self, argv: tuple[str, ...]) -> CommandResult:
        rest = list(argv[1:])
        user: int | None = None
        if rest[0] == "--user":
            user = int(rest[1])
            rest = rest[2:]
        verb, namespace = rest[0], rest[1]
        if namespace != "global" and user is None:
            user = self.current_user
        if namespace == "global":
            user = None
        if verb == "list":
            lines = [
                f"{key}={value}"
                for (ns, owner, key), value in sorted(
                    self.settings.items(), key=lambda item: item[0][2]
                )
                if ns == namespace and owner == user
            ]
            return self._ok(argv, "\n".join(lines) + ("\n" if lines else ""))
        key = rest[2]
        slot = (namespace, user, key)
        if verb == "get":
            return self._ok(argv, self.settings.get(slot, "null") + "\n")
        if verb == "put":
            self.settings[slot] = rest[3]
            return self._ok(argv)
        if verb == "delete":
            existed = self.settings.pop(slot, None) is not None
            return self._ok(argv, f"Deleted {int(existed)} rows\n")
        return self._err(argv, f"Invalid command: {verb}")

    # --- pm --------------------------------------------------------------------------

    @staticmethod
    def _user_arg(args: list[str], default: int) -> tuple[int, list[str]]:
        if "--user" in args:
            index = args.index("--user")
            user = int(args[index + 1])
            return user, args[:index] + args[index + 2 :]
        return default, args

    def _pm(self, argv: tuple[str, ...]) -> CommandResult:
        verb = argv[1]
        user, rest = self._user_arg(list(argv[2:]), self.current_user)
        if verb == "help":
            return self._ok(argv, self._pm_help())
        if verb == "list":
            return self._pm_list(argv, rest, user)
        if verb in {"hide", "unhide"}:
            state = self._state(rest[-1], user)
            if state is None:
                return self._err(argv, f"Error: Unknown package: {rest[-1]}")
            state.hidden = verb == "hide"
            return self._ok(
                argv, f"Package {rest[-1]} new hidden state: {str(state.hidden).lower()}\n"
            )
        if verb in {"enable", "disable-user", "default-state"}:
            state = self._state(rest[-1], user)
            if state is None:
                return self._err(argv, f"Error: Unknown package: {rest[-1]}")
            state.enabled = {"enable": 1, "disable-user": 3, "default-state": 0}[verb]
            words = {1: "enabled", 3: "disabled-user", 0: "default"}
            return self._ok(argv, f"Package {rest[-1]} new state: {words[state.enabled]}\n")
        if verb in {"grant", "revoke"}:
            return self._grant(argv, rest, user, verb == "grant")
        if verb == "path":
            package = self.packages.get(rest[-1])
            state = package.get(user) if package else None
            if package is None or state is None or not state.installed:
                return CommandResult(argv, 1, "", "")
            paths = [f"package:{self._apk_path(package, i)}" for i in range(len(package.apks))]
            return self._ok(argv, "\n".join(paths) + "\n")
        if verb.startswith("install") or verb == "uninstall":
            return self._install(argv, verb, rest, user)
        return self._err(argv, f"Unknown command: {verb}")

    def _pm_help(self) -> str:
        lines = ["Package manager (package) commands:", "  help", "    Print this help text.", ""]
        for name in self.pm_commands:
            lines += [f"  {name} [--user USER_ID] PACKAGE", "    Does the thing.", ""]
        return "\n".join(lines) + "\n"

    def _pm_list(self, argv: tuple[str, ...], rest: list[str], user: int) -> CommandResult:
        if rest[0] == "users":
            lines = ["Users:"]
            for item in self.users:
                running = " running" if item.running else ""
                lines.append(f"\tUserInfo{{{item.user_id}:{item.name}:{item.flags_hex}}}{running}")
            return self._ok(argv, "\n".join(lines) + "\n")
        if rest[0] == "features":
            return self._ok(argv, "".join(f"feature:{name}\n" for name in self.features))
        flags = set(rest[1:])
        lines = []
        for package in sorted(self.packages.values(), key=lambda item: item.name):
            state = package.get(user)
            if state is None:
                continue
            if not (state.installed and not state.hidden) and "-u" not in flags:
                continue
            if ("-3" in flags and package.system) or ("-s" in flags and not package.system):
                continue
            if "-d" in flags and state.enabled not in (2, 3, 4):
                continue
            line = f"package:{package.name}"
            if "--show-versioncode" in flags:
                line += f" versionCode:{package.version_code}"
            if "-i" in flags:
                line += f"  installer={package.installer or 'null'}"
            if "-U" in flags:
                line += f" uid:{package.uid}"
            lines.append(line)
        return self._ok(argv, "".join(line + "\n" for line in lines))

    def _state(self, package: str, user: int) -> PackageState | None:
        item = self.packages.get(package)
        return None if item is None else item.get(user)

    def _grant(
        self, argv: tuple[str, ...], rest: list[str], user: int, grant: bool
    ) -> CommandResult:
        package, permission = rest[0], rest[1]
        item = self.packages.get(package)
        state = item.get(user) if item else None
        if item is None or state is None:
            return self._err(
                argv,
                "Exception occurred while executing 'grant':\n"
                f"java.lang.IllegalArgumentException: Unknown package: {package}",
            )
        if item.permissions and permission not in item.permissions:
            return self._err(
                argv,
                "Exception occurred while executing 'grant':\njava.lang.SecurityException: "
                f"Package {package} has not requested permission {permission}",
            )
        before = state.granted.get(permission)
        state.granted[permission] = grant

        def undo() -> None:
            if before is None:
                state.granted.pop(permission, None)
            else:
                state.granted[permission] = before

        self._remember(undo)
        return self._ok(argv)

    def _install(
        self, argv: tuple[str, ...], verb: str, rest: list[str], user: int
    ) -> CommandResult:
        if verb == "install-create":
            total = int(rest[rest.index("-S") + 1]) if "-S" in rest else 0
            if total > self.data_free_kib * 1024:
                return self._ok(argv, "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]\n")
            number = self.next_session
            self.next_session += 1
            self.sessions[number] = {"user": user, "total": total, "files": []}
            return self._ok(argv, f"Success: created install session [{number}]\n")
        if verb == "install-write":
            size, session_text, name, remote = rest[1], rest[2], rest[3], rest[4]
            session = self.sessions.get(int(session_text))
            data = self.files.get(remote)
            if session is None or data is None:
                return self._err(argv, f"Error: unable to open file: {remote}")
            if len(data) != int(size):
                return self._ok(argv, "Failure [INSTALL_FAILED_INVALID_APK: size mismatch]\n")
            files = session["files"]
            assert isinstance(files, list)
            files.append((name, data))
            return self._ok(argv, f"Success: streamed {size} bytes\n")
        if verb == "install-commit":
            return self._commit(argv, int(rest[0]))
        if verb == "install-abandon":
            self.sessions.pop(int(rest[0]), None)
            return self._ok(argv, "Success\n")
        if verb == "install-existing":
            item = self.packages.get(rest[-1])
            if item is None:
                return self._ok(argv, f"Package {rest[-1]} doesn't exist\n")
            item.users.setdefault(user, PackageState(installed=False)).installed = True
            return self._ok(argv, f"Package {rest[-1]} installed for user: {user}\n")
        if verb == "uninstall":
            state = self._state(rest[-1], user)
            if state is None or not state.installed:
                return self._ok(argv, "Failure [DELETE_FAILED_INTERNAL_ERROR]\n")
            state.installed = False
            package = self.packages[rest[-1]]
            if not package.system and not any(s.installed for _u, s in package.items()):
                # Как PackageManagerService: обычный пакет, которого больше нет ни у
                # одного пользователя, удаляется из системы целиком.
                del self.packages[rest[-1]]
            return self._ok(argv, "Success\n")
        return self._err(argv, f"Unknown command: {verb}")

    def _commit(self, argv: tuple[str, ...], session_id: int) -> CommandResult:
        session = self.sessions.pop(session_id, None)
        if session is None:
            return self._err(argv, f"Error: Unknown session {session_id}")
        files = session["files"]
        assert isinstance(files, list)
        ok, message, _package = self._apply_apks(
            [data for _name, data in files], int(str(session["user"])), allow_downgrade=False
        )
        return self._ok(argv, "Success\n" if ok else f"Failure [{message}]\n")

    def _apply_apks(
        self, datas: list[bytes], user: int, *, allow_downgrade: bool
    ) -> tuple[bool, str, str | None]:
        """Общий разбор и установка набора APK для сессии pm и программного помощника.

        allow_downgrade: помощник ставит с флагом REQUEST_DOWNGRADE (0x80), команда pm — нет.
        Возвращает (успех, сообщение/код, имя пакета).
        """
        metas = [_apk_meta(data) for data in datas]
        if not datas or any(meta is None for meta in metas):
            return False, "INSTALL_PARSE_FAILED_NOT_APK", None
        names = {str(meta["package"]) for meta in metas if meta is not None}
        if len(names) != 1:
            return False, "INSTALL_FAILED_INVALID_APK: split mismatch", None
        package = names.pop()
        base = [meta for meta in metas if meta is not None and meta.get("split") is None]
        if len(base) != 1:
            return False, "INSTALL_FAILED_INVALID_APK: Missing split for base", None
        version = int(str(base[0]["version_code"]))
        existing = self.packages.get(package)
        if existing is not None and existing.version_code > version and not allow_downgrade:
            return False, "INSTALL_FAILED_VERSION_DOWNGRADE", None
        ordered = [
            data
            for data, meta in zip(datas, metas, strict=True)
            if meta and meta.get("split") is None
        ]
        ordered += [
            data
            for data, meta in zip(datas, metas, strict=True)
            if meta and meta.get("split") is not None
        ]
        permissions = base[0].get("permissions") or []
        assert isinstance(permissions, list)
        if existing is None:
            existing = self.add_package(
                package,
                version_code=version,
                apks=ordered,
                permissions=[str(p) for p in permissions],
            )
            for other in self.users:
                existing.users[other.user_id] = PackageState(installed=False)
        existing.version_code = version
        existing.apks = ordered
        existing.installer = "com.android.shell"
        state = existing.users.setdefault(user, PackageState())
        state.installed = True
        state.stopped = True
        return True, "Success", package

    def _env(self, argv: tuple[str, ...]) -> CommandResult:
        """`env VAR=... app_process64 /system/bin <Main> ...`: запуск DEX-помощника установки."""
        index = 1
        classpath: str | None = None
        while index < len(argv) and "=" in argv[index] and not argv[index].startswith("/"):
            key, _, value = argv[index].partition("=")
            if key == "CLASSPATH":
                classpath = value
            index += 1
        rest = argv[index:]
        if not rest or rest[0] not in {"app_process64", "app_process", "app_process32"}:
            return self._err(
                argv, f"env: {rest[0] if rest else ''}: inaccessible or not found", 127
            )
        if rest[0] == "app_process64" and not self.has_app_process64:
            return self._err(argv, "app_process64: not found", 127)
        return self._app_process(argv, classpath, rest[1:])

    def _app_process(
        self, argv: tuple[str, ...], classpath: str | None, rest: tuple[str, ...]
    ) -> CommandResult:
        # rest = (<каталог>, <Main>, <команда>, ...): путь, класс помощника и его аргументы.
        if classpath is None or classpath not in self.files:
            return self._helper(argv, False, "7", "ClassNotFoundException: нет helper.dex")
        if self.settings.get(("global", None, "hidden_api_policy")) != "1":
            return self._helper(argv, False, "6", "hidden API access blocked")
        args = list(rest[2:])
        command = args[0] if args else ""
        user = self.current_user
        if "--user" in args:
            user = int(args[args.index("--user") + 1])
        if self.install_disabled:
            return self._helper(argv, False, "2", "SecurityException: adb install be disabled")
        if command == "probe":
            return self._helper(argv, True, None, None, extra="probe=1")
        if command != "install":
            return self._helper(argv, False, "9", f"unknown command {command!r}")
        apks = args[args.index("--user") + 2 :] if "--user" in args else args[1:]
        datas = [self.files[a] for a in apks if a in self.files]
        if len(datas) != len(apks) or not datas:
            return self._helper(argv, False, "7", "нет файла APK на машине")
        ok, message, package = self._apply_apks(datas, user, allow_downgrade=True)
        if not ok:
            return self._helper(argv, False, "3", message)
        session = self.next_session
        self.next_session += 1
        return self._helper(argv, True, None, None, extra=f"package={package} session={session}")

    def _helper(
        self,
        argv: tuple[str, ...],
        ok: bool,
        code: str | None,
        message: str | None,
        *,
        extra: str = "",
    ) -> CommandResult:
        if ok:
            line = f"BZ3X-INSTALL status=SUCCESS {extra}".rstrip()
            return self._ok(argv, line + "\n")
        line = f"BZ3X-INSTALL status=FAILURE code={code} message={message}"
        return CommandResult(argv, 1, line + "\n", "")

    # --- am --------------------------------------------------------------------------

    def _am(self, argv: tuple[str, ...]) -> CommandResult:
        verb = argv[1]
        if verb == "get-current-user":
            if self._revert is not None:
                user, left = self._revert
                self._revert = (user, left - 1) if left > 1 else None
                if left <= 1:
                    self.current_user = user
            return self._ok(argv, f"{self.current_user}\n")
        if verb == "switch-user":
            wanted = int(argv[2])
            if not any(item.user_id == wanted for item in self.users):
                return CommandResult(argv, 255, "", f"Error: user {wanted} does not exist\n")
            if self.am_switch_ignored:
                return self._ok(argv)
            return self._switch_user(argv, wanted)
        if verb == "get-started-user-state":
            wanted = int(argv[2])
            started = next((item for item in self.users if item.user_id == wanted), None)
            if started is None or (wanted != self.current_user and not started.running):
                return self._ok(argv, f"User is not started: {wanted}\n")
            lock = "RUNNING_LOCKED" if started.credential else "RUNNING_UNLOCKED"
            return self._ok(argv, lock + "\n")
        if verb == "get-config":
            locales = (self.config_locale or self.locale() or "en-US").split(",")
            tags = ",".join(tag.replace("-", "-r", 1) for tag in locales)
            return self._ok(
                argv,
                "abi: arm64-v8a\n"
                f"config: mcc0-mnc0-{tags}-ldltr-sw720dp-land-car-notnight-2560x1440-v{self.sdk}\n",
            )
        user, rest = self._user_arg(list(argv[2:]), self.current_user)
        if verb == "force-stop":
            state = self._state(rest[-1], user)
            if state is not None:
                state.stopped = True
                # Как Android: включённую службу спецвозможностей система сразу подключает
                # заново, процесс приложения поднимается, флаг остановки сбрасывается.
                enabled = self.settings.get(("secure", user, "enabled_accessibility_services"))
                if state.installed and rest[-1] + "/" in (enabled or ""):
                    state.stopped = False
            for shown in self.activities.values():
                shown[:] = [comp for comp in shown if not comp.startswith(rest[-1] + "/")]
            return self._ok(argv)
        if verb == "broadcast":
            component = rest[rest.index("-n") + 1]
            package = component.split("/")[0]
            state = self._state(package, user)
            head = f"Broadcasting: Intent {{ flg=0x20 cmp={component} }}\n"
            if (
                component == f"{ASSISTANT_PACKAGE}/.ConfigReceiver"
                and self.config_receiver
                and state is not None
                and state.installed
                and "--es" in rest
            ):
                token = rest[rest.index("--es") + 2].encode()
                state.token_sha = sha256(token)
                state.stopped = False
                answer = json.dumps({"ok": True, "sha": state.token_sha})
                return self._ok(argv, head + f'Broadcast completed: result=-1, data="{answer}"\n')
            if (
                component != f"{ASSISTANT_PACKAGE}/.StatusReceiver"
                or state is None
                or not state.installed
            ):
                return self._ok(argv, head + "Broadcast completed: result=0\n")
            mic = state.granted.get("android.permission.RECORD_AUDIO", False)
            overlay = state.appops.get("SYSTEM_ALERT_WINDOW") == "allow"
            services = self.settings.get(("secure", user, "enabled_accessibility_services")) or ""
            data = (
                f"sha={state.token_sha or ''};mic={int(mic)};overlay={int(overlay)};"
                f"carui={int(package + '/' in services)}"
            )
            return self._ok(argv, head + f'Broadcast completed: result=-1, data="{data}"\n')
        if verb == "start":
            component = rest[rest.index("-n") + 1]
            display = int(rest[rest.index("--display") + 1]) if "--display" in rest else 0
            package = component.split("/")[0]
            state = self._state(package, user)
            if state is None or not state.installed:
                return self._ok(
                    argv, f"Error type 3\nError: Activity class {{{component}}} does not exist.\n"
                )
            if display not in {item.display_id for item in self.displays}:
                return self._ok(argv, f"Error: Display {display} does not exist\n")
            target = next(item for item in self.displays if item.display_id == display)
            if "FLAG_PRIVATE" in target.flags and not self.private_display_launch:
                return self._err(
                    argv,
                    "Exception occurred while executing 'start':\n"
                    "java.lang.SecurityException: Permission Denial: starting Intent "
                    f"{{ cmp={component} }} from null (pid=4242, uid=2000) "
                    f"not allowed on display {display}",
                )
            state.stopped = False
            self.activities.setdefault(display, []).append(component)
            if "--es" in rest and rest[rest.index("--es") + 1] == "token":
                # Приложение ассистента пишет SHA-256 полученного ключа в свою папку.
                token = rest[rest.index("--es") + 2].encode()
                marker = f"/storage/emulated/{user}/Android/data/{package}/files/token.sha256"
                self.files[marker] = (sha256(token) + "\n").encode()
                state.token_sha = sha256(token)
            return self._ok(
                argv,
                f"Starting: Intent {{ cmp={component} }}\nStatus: ok\nActivity: {component}\n"
                "TotalTime: 310\nWaitTime: 330\nComplete\n",
            )
        return self._err(argv, f"Unknown command: {verb}")

    # --- appops ------------------------------------------------------------------------

    def _appops(self, argv: tuple[str, ...]) -> CommandResult:
        verb = argv[1]
        if verb == "write-settings":
            self.appops_unsaved.clear()
            return self._ok(argv)
        user, rest = self._user_arg(list(argv[2:]), self.current_user)
        state = self._state(rest[0], user)
        if state is None:
            return self._err(argv, f"Error: Unknown package: {rest[0]}")
        if verb == "set":
            # Как AppOpsService: режим ложится на диск с задержкой, до этого его теряет adb reboot.
            self.appops_unsaved.append((state, rest[1], state.appops.get(rest[1])))
            state.appops[rest[1]] = rest[2]
            return self._ok(argv)
        if verb == "get":
            mode = state.appops.get(rest[1])
            if mode is None:
                return self._ok(argv, "No operations.\n")
            return self._ok(argv, f"{rest[1]}: {mode}; time=+1m2s ago\n")
        return self._err(argv, f"Unknown command: {verb}")

    # --- cmd ----------------------------------------------------------------------------

    def _cmd(self, argv: tuple[str, ...]) -> CommandResult:
        if argv[1] == "-l":
            return self._ok(argv, "".join(f"{name}\n" for name in self.cmd_services))
        service = argv[1]
        if service not in self.cmd_services:
            return self._err(argv, f"cmd: Can't find service: {service}", 20)
        rest = argv[2:]
        if service == "overlay":
            return self._overlay(argv, list(rest))
        if service == "alarm":
            if rest[0] == "help":
                extra = "  set-timezone TZ\n    Set the system timezone to TZ.\n"
                return self._ok(
                    argv,
                    "Alarm manager service (alarm) commands:\n  set-time TIME\n"
                    + (extra if self.timezone_command else ""),
                )
            if rest[0] == "set-timezone" and self.timezone_command:
                self.props["persist.sys.timezone"] = rest[1]
                return self._ok(argv)
            return self._err(argv, f"Unknown command: {rest[0]}", 255)
        if service == "deviceidle":
            if len(rest) == 1:
                lines = [
                    f"{kind},{package},{self._uid(package)}"
                    for package, kinds in sorted(self.deviceidle.items())
                    for kind in sorted(kinds)
                ]
                return self._ok(argv, "\n".join(lines) + "\n")
            change = rest[1]
            package = change[1:]
            before_kinds = set(self.deviceidle.get(package, set()))
            kinds = self.deviceidle.setdefault(package, set())
            self._remember(lambda: self._restore_deviceidle(package, before_kinds))
            if change.startswith("+"):
                kinds.add("user")
                return self._ok(argv, f"Added: {package}\n")
            kinds.discard("user")
            if not kinds:
                self.deviceidle.pop(package)
            return self._ok(argv, f"Removed: {package}\n")
        if service == "notification":
            verb, component, user_text = rest[0], rest[1], rest[2]
            slot = ("secure", int(user_text), "enabled_notification_listeners")
            current = [item for item in self.settings.get(slot, "").split(":") if item]
            if verb == "allow_listener" and component not in current:
                current.append(component)
            if verb == "disallow_listener":
                current = [item for item in current if item != component]
            if current:
                self.settings[slot] = ":".join(current)
            else:
                self.settings.pop(slot, None)
            return self._ok(argv)
        if service == "role":
            user, remaining = self._user_arg(list(rest[1:]), self.current_user)
            holders = self.roles.get((user, remaining[-1]), [])
            return self._ok(argv, "".join(f"{name}\n" for name in holders))
        if service == "package":
            return self._ok(
                argv,
                "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                f"{self.launcher}\n",
            )
        if service == "wifi":
            return self._ok(argv, "Wifi is enabled\nWifi is not connected\n")
        if service == "car_service":
            return self._vhal(argv, rest)
        return self._err(argv, f"Unknown command: {' '.join(rest)}")

    def _uid(self, package: str) -> int:
        item = self.packages.get(package)
        return item.uid if item else 1000

    def _switch_user(self, argv: tuple[str, ...], wanted: int) -> CommandResult:
        if self.revert_switch:
            self._revert = (self.current_user, 2)
        previous = next((u for u in self.users if u.user_id == self.current_user), None)
        self.current_user = wanted
        if previous is not None and int(previous.flags_hex, 16) & 0x100:
            # Временный профиль (гость) Android удаляет, как только с него ушли.
            self.users.remove(previous)
        return self._ok(argv)

    def _vhal(self, argv: tuple[str, ...], rest: tuple[str, ...]) -> CommandResult:
        if rest[0] == "switch-user":
            wanted = int(rest[1])
            if not any(item.user_id == wanted for item in self.users):
                return self._ok(argv, "UserSwitchResult: status=STATUS_INVALID_REQUEST\n")
            self._switch_user(argv, wanted)
            return self._ok(argv, "UserSwitchResult: status=STATUS_SUCCESSFUL\n")
        if rest[0] != "get-property-value":
            return self._err(argv, f"Unknown command: {rest[0]}")
        prop = int(rest[1], 0)
        values: dict[int, str | None] = {
            0x11100100: self.vin,
            0x11400400: str(self.gear),
            0x11200402: "true" if self.parking_brake else "false",
            0x11400409: str(self.ignition),
            0x11600207: str(self.speed),
        }
        value = values.get(prop)
        if not self.vhal_readable or value is None:
            return self._ok(
                argv,
                "java.lang.SecurityException: requires android.car.permission.CAR_IDENTIFICATION\n",
            )
        if self.sdk <= 30:
            return self._ok(
                argv,
                f"CarPropertyValue{{mPropertyId=0x{prop:x}, mAreaId=0, mStatus=0, "
                f"mTimestamp=6547054598, mValue={value}}}\n",
            )
        if prop == 0x11100100:
            arrays = (
                f"floatValues: [], int32Values: [], int64Values: [], bytes: [], string: {value}"
            )
        elif prop == 0x11600207:
            arrays = (
                f"floatValues: [{value}], int32Values: [], int64Values: [], bytes: [], string: "
            )
        elif prop == 0x11200402:
            flag = int(value == "true")
            arrays = f"floatValues: [], int32Values: [{flag}], int64Values: [], bytes: [], string: "
        else:
            arrays = (
                f"floatValues: [], int32Values: [{value}], int64Values: [], bytes: [], string: "
            )
        return self._ok(
            argv, f"Property:0x{prop:x}, status: 0, timestamp: 6547054598, zone: 0x0, {arrays}\n"
        )

    # --- dumpsys -------------------------------------------------------------------------

    def _overlay(self, argv: tuple[str, ...], rest: list[str]) -> CommandResult:
        if rest[0] == "help":
            extra = "  fabricate --target PACKAGE ...\n" if self.sdk >= 31 else ""
            return self._ok(
                argv, "Overlay manager (overlay) commands:\n  list\n  enable\n  dump\n" + extra
            )
        _user, args = self._user_arg(rest[1:], self.current_user)
        verb = rest[0]
        if verb == "list":
            lines = ["android"] + [
                f"{'[x]' if enabled else '[ ]'} {name}" for name, enabled in self.overlays.items()
            ]
            return self._ok(argv, "\n".join(lines) + "\n")
        if verb in {"enable", "disable"}:
            name = args[-1]
            if name not in self.overlays:
                return self._err(argv, f"Error: Unable to update target package for {name}", 1)
            self.overlays[name] = verb == "enable"
            return self._ok(argv)
        if verb == "dump":
            name = args[-1]
            if not self.overlay_dump_state:
                return self._ok(argv, "OverlayManagerService dump\n")
            if name not in self.overlays:
                return self._ok(argv, "")
            state = "STATE_ENABLED" if self.overlays[name] else "STATE_DISABLED"
            return self._ok(argv, f"{state}\n")
        if verb == "fabricate":
            return self._err(argv, "Error: must be root to fabricate overlays through the shell", 1)
        return self._err(argv, f"Unknown command: {verb}", 255)

    def _dumpsys(self, argv: tuple[str, ...]) -> CommandResult:
        service = argv[1]
        if service == "user":
            lines = ["Users:"]
            for item in self.users:
                state = "RUNNING_UNLOCKED" if item.user_id == self.current_user else "-1"
                lines.append(f"  UserInfo{{{item.user_id}:{item.name}:{item.flags_hex}}} {state}")
                restrictions = sorted(self.user_restrictions.get(item.user_id, set()))
                lines.append("    Restrictions:")
                lines += [f"      {name}" for name in restrictions] or ["      none"]
            lines.append(f"  Current user: {self.current_user}")
            return self._ok(argv, "\n".join(lines) + "\n")
        if service == "lock_settings":
            if not self.lock_settings_dump:
                return CommandResult(argv, 255, "", "Can't find service: lock_settings\n")
            lines = ["Current lock settings service state:", "", "User State:"]
            for item in self.users:
                kind = "2" if item.credential else "-1"
                sid = "5a3c9e1f0b2d4c6e" if item.credential else "0"
                lines += [f"  User {item.user_id}", f"    SID: {sid}", "    Quality: 0"]
                lines += [f"    CredentialType: {kind}", "    SeparateChallenge: false"]
            return self._ok(argv, "\n".join(lines) + "\n")
        if service == "package":
            return self._dumpsys_package(argv, argv[2])
        if service == "display":
            return self._ok(argv, self._dumpsys_display())
        if service == "power":
            return self._ok(
                argv,
                "POWER MANAGER (dumpsys power)\n\nPower Manager State:\n  mDirty=0x0\n"
                f"  mWakefulness={self.wakefulness}\n  mWakefulnessChanging=false\n",
            )
        if service == "car_service":
            name = argv[3] if len(argv) > 3 else ""
            return self._ok(argv, self._car_dump(name))
        if service == "audio":
            lines = ["Audio Focus stack entries (last is top of stack):"]
            lines += [
                f"  source:android.os.BinderProxy@1 -- pack: {p} -- client: x -- gain: GAIN "
                "-- flags:  -- loss: none -- uid: 10050"
                for p in self.focus_owners
            ]
            lines += ["", "RecordActivityMonitor dump time: 10:00:00.000"]
            lines += [
                f"  session:12 -- source:VOICE_RECOGNITION -- uid:10060 -- pack:{p}"
                for p in self.recording
            ]
            return self._ok(argv, "\n".join(lines) + "\n")
        if service == "activity" and len(argv) > 2 and argv[2] == "processes":
            return self._ok(argv, self._processes_dump(argv[3] if len(argv) > 3 else ""))
        if service == "activity":
            lines = []
            for display, components in sorted(self.activities.items()):
                lines.append(f"Display #{display} (activities from top to bottom):")
                lines += [
                    f"  * ActivityRecord{{1a2b u{self.current_user} {comp} t12}}"
                    for comp in components
                ]
            return self._ok(argv, "\n".join(lines) + "\n")
        return self._ok(argv, f"Can't find service: {service}\n")

    def _processes_dump(self, package: str) -> str:
        lines = ["ACTIVITY MANAGER RUNNING PROCESSES (dumpsys activity processes)"]
        for name in [package] if package else sorted(self.packages):
            if name not in self.packages:
                continue
            uid = self.packages[name].uid
            for user in self._app_running(name):
                record = f"{self._app_pid(name, user)}:{name}/u{user}a{uid % 100_000 - 10_000}"
                lines.append(f"  *APP* UID {uid} ProcessRecord{{1a2b {record}}}")
        return "\n".join(lines) + "\n"

    def _dumpsys_package(self, argv: tuple[str, ...], name: str) -> CommandResult:
        if name == "com.android.shell":
            lines = [
                "Packages:",
                "  Package [com.android.shell] (1f2e3d):",
                "    userId=2000",
                "    install permissions:",
            ]
            lines += [f"      {perm}: granted=true" for perm in sorted(self.shell_permissions)]
            return self._ok(argv, "\n".join(lines) + "\n")
        item = self.packages.get(name)
        if item is None:
            return self._ok(argv, "Dexopt state:\n  Unable to find package: " + name + "\n")
        lines = [
            "Packages:",
            f"  Package [{name}] (4f2a1c0):",
            f"    userId={item.uid}",
            f"    versionCode={item.version_code} minSdk=28 targetSdk={self.sdk}",
            "    install permissions:",
            "      android.permission.INTERNET: granted=true",
        ]
        for user, state in item.items():
            lines.append(
                f"    User {user}: ceDataInode=4242 installed={str(state.installed).lower()} "
                f"hidden={str(state.hidden).lower()} suspended=false distractionFlags=0 "
                f"stopped={str(state.stopped).lower()} notLaunched=false enabled={state.enabled} "
                "instant=false virtual=false"
            )
            if state.granted:
                lines.append("      runtime permissions:")
                lines += [
                    f"        {perm}: granted={str(value).lower()}, flags=[ USER_SET ]"
                    for perm, value in sorted(state.granted.items())
                ]
        return self._ok(argv, "\n".join(lines) + "\n")

    def _dumpsys_display(self) -> str:
        lines = [
            "DISPLAY MANAGER (dumpsys display)",
            "",
            f"Logical Displays: size={len(self.displays)}",
        ]
        for display in self.displays:
            flags = "".join(f", {flag}" for flag in display.flags)
            owner = f", owner {display.owner} (uid 1000)" if display.owner else ""
            density = f"density {display.density} ({display.dpi} x {display.dpi}) dpi"
            if self.sdk <= 30:
                info = (
                    f'DisplayInfo{{"{display.name}, displayId {display.display_id}", uniqueId '
                    f'"local:{display.display_id}", app {display.width} x {display.height}, real '
                    f"{display.width} x {display.height}, "
                    f"largest app {display.width} x {display.height}, "
                    f"mode {display.display_id + 1}, {density}, layerStack {display.display_id}, "
                    f"type {display.kind}, "
                    f"address {{port={display.display_id}, model=0x0}}, state ON"
                    f"{owner}{flags}, removeMode 0}}"
                )
            else:
                info = (
                    f'DisplayInfo{{"{display.name}", displayId {display.display_id}, '
                    f"displayGroupId 0{flags}, real {display.width} x {display.height}, "
                    f"largest app {display.width} x {display.height}, rotation 0, state ON, "
                    f"committedState ON, type {display.kind}, "
                    f'uniqueId "local:{display.display_id}", '
                    f"app {display.width} x {display.height}, "
                    f"{density}, layerStack {display.display_id}{owner}, removeMode 0}}"
                )
            lines += [
                f"  Display {display.display_id}:",
                f"    mDisplayId={display.display_id}",
                f"    mBaseDisplayInfo={info}",
            ]
        return "\n".join(lines) + "\n"

    def _car_dump(self, name: str) -> str:
        if name == "CarPowerManagementService":
            return (
                "*PowerManagementService*\n"
                f"mCurrentState:CpmsState canPostpone=false, carPowerStateListenerState=6, "
                f"mCanSleep=false, {self.cpms_state}\n"
                "mShutdownStartTime: 0\n"
            )
        if name == "CarOccupantZoneService":
            displays = "".join(
                f"{{displayId={display} displayType={kind}}}"
                for display, kind in sorted(self.zones.items())
            )
            return (
                "*OccupantZoneService*\n**mOccupantsConfig**\n"
                " zoneId=0 info:OccupantZoneInfo{zoneId=0 type=0 seat=1}\n"
                "**mActiveOccupantConfigs**\n"
                f" zoneId=0 config:{{userId={self.current_user} displays:{displays} "
                "audioZoneId=0}\n"
            )
        if name == "InstrumentClusterService":
            return "**InstrumentClusterService**\nrenderer service: null\n"
        return f"*{name}*\n"


_WRITE_PM = frozenset(
    {
        "hide",
        "unhide",
        "enable",
        "disable-user",
        "default-state",
        "grant",
        "revoke",
        "install",
        "install-create",
        "install-write",
        "install-commit",
        "install-abandon",
        "install-existing",
        "uninstall",
    }
)


def _is_write(command: tuple[str, ...]) -> bool:
    head = command[0]
    if head == "pm":
        return command[1] in _WRITE_PM
    if head == "settings":
        return "put" in command or "delete" in command
    if head in {"svc", "mkdir", "rm", "push", "reboot", "mv", "cp"}:
        return True
    if head == "env":
        return "app_process64" in command and "install" in command
    if head == "appops":
        return command[1] in {"set", "write-settings"}
    if head == "am":
        if command[1] == "broadcast":
            return any(part.endswith("/.ConfigReceiver") for part in command)
        return command[1] in {"start", "force-stop", "switch-user"}
    if head == "cmd" and len(command) > 2 and command[1] == "overlay":
        return command[2] in {"enable", "disable", "fabricate"}
    if head == "cmd" and len(command) > 2 and command[1] == "alarm":
        return command[2] == "set-timezone"
    if head == "cmd" and len(command) > 3 and command[1] == "deviceidle":
        return True
    return head == "cmd" and command[1] == "notification"
