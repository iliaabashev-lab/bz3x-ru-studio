"""Стресс-тесты кнопки 3 на двух профилях: машина Android 11 (приборка в QNX) и двойник AAOS 14.

Сбои ставятся в точки записи из настоящей последовательности команд прогона:
выдернутый кабель в каждом модуле, сон (STR) с выключенным экраном и с потерей
связи, самопроизвольная перезагрузка, двойное падение SystemUI, отказы прав,
мало места на /data, испорченный при передаче файл, испорченный файл каталога,
зависшая команда adb, машина, не вернувшаяся после перезагрузки.

После сбоя проверяется, что машина в понятном состоянии (временная папка убрана,
удержание экрана снято, сессий установки не осталось), а повторное нажатие
доводит работу до того же итога, что и прогон без сбоев. У поддельной машины
язык применяется только после перезагрузки, как у настоящей магнитолы.
"""

from __future__ import annotations

from pathlib import Path

import pytest

from bz3x_studio.cli import main
from bz3x_studio.orchestrator.plan import list_runs, load_run
from tests.apk_builder import ASSISTANT, COARSE, FINE, MIC, MUSIC, NAVI, NOTIFY
from tests.conftest import VIN_A
from tests.fake_car import FakeCar, PackageState
from tests.visit_kit import DRIVER, HIDDEN, answers, attach, last_report, visits

PROFILES = ("android11", "android14")
TMP = "/data/local/tmp/bz3x"
HELPER_DEX = f"{TMP}/helper.dex"
# Установка пакета одной командой: помощник из app_process64 вместо серии pm install-*.
INSTALL = f"env CLASSPATH={HELPER_DEX} app_process64 /system/bin ru.bz3x.installer.Main install"
RUSSIAN = "ru-RU,en-US"
DENIED = "java.lang.SecurityException: Permission Denial: shell uid 2000"
STAY_ON = ("global", None, "stay_on_while_plugged_in")
SESSION_WRITES = {
    ("rm", "-rf", TMP),
    ("svc", "power", "stayon", "true"),
    ("settings", "delete", "global", "stay_on_while_plugged_in"),
}


def make_car(profile: str, **changes: object) -> FakeCar:
    if profile == "android11":
        car = FakeCar.android11(**changes)
    else:
        car = FakeCar.android14(vin=VIN_A, **changes)
    car.config_locale = car.locale(DRIVER)
    return car


def press(tmp_path: Path, *extra: str) -> int:
    return main(["run", "--yes", "--answers", answers(tmp_path), *extra])


def installed(car: FakeCar, package: str, user: int = DRIVER) -> bool:
    state = car.packages[package].get(user) if package in car.packages else None
    return state is not None and state.installed


def assert_session_closed(car: FakeCar) -> None:
    assert not [path for path in car.files if path.startswith(TMP)], "временная папка убрана"
    assert STAY_ON not in car.settings, "удержание экрана возвращено к заводскому"
    assert not car.sessions, f"незакрытые сессии установки: {sorted(car.sessions)}"


def assert_complete(car: FakeCar, profile: str) -> None:
    """Итог прогона без сбоев: всё записано, только водителю, язык применён."""
    assert car.locale(DRIVER) == RUSSIAN
    assert car.config_locale == RUSSIAN, "язык применён перезагрузкой"
    assert car.packages[HIDDEN][DRIVER].hidden
    for package in (ASSISTANT, NAVI, MUSIC):
        state = car.packages[package][DRIVER]
        assert state.installed, package
        assert not installed(car, package, 0), f"{package} только водителю"
        assert package in car.deviceidle, package
        assert state.appops.get("RUN_IN_BACKGROUND") == "allow", package
        assert state.appops.get("RUN_ANY_IN_BACKGROUND") == "allow", package
    assistant = car.packages[ASSISTANT][DRIVER]
    assert assistant.granted.get(MIC)
    assert assistant.appops.get("SYSTEM_ALERT_WINDOW") == "allow"
    assert assistant.stopped is False
    navi = {name for name, on in car.packages[NAVI][DRIVER].granted.items() if on}
    assert navi == {FINE, COARSE, MIC} | ({NOTIFY} if car.sdk >= 33 else set())
    if profile == "android14":
        listeners = car.settings.get(("secure", DRIVER, "enabled_notification_listeners")) or ""
        assert "NavListener" not in listeners, "на приборку программа ничего не выводит"
        assert not any("ClusterActivity" in name for name in car.activities.get(2, []))
    assert_session_closed(car)


def finish(bundle: Path, tmp_path: Path, car: FakeCar, profile: str) -> str:
    """Повторное нажатие после устранения сбоя доводит визит до конца."""
    code = press(tmp_path)
    report = last_report(bundle)
    assert code == 0, report
    assert_complete(car, profile)
    assert visits(bundle) == 1, "повторное нажатие продолжает тот же визит"
    assert "ИТОГ: готово." in report
    for raw in ("localization.center", "cluster", "voice", "apps"):
        assert f"\n  {raw}:" not in report, f"внутреннее имя модуля в отчёте: {raw}"
    return report


def stopped(bundle: Path) -> str:
    report = last_report(bundle)
    assert "ОСТАНОВКА" in report
    assert "ИТОГ: работа не закончена" in report
    return report


# --- выдернутый кабель ------------------------------------------------------------------

CUTS = [
    ("android11", "settings --user 10 put system system_locales"),
    ("android11", "pm hide"),
    ("android11", "push base.apk"),
    ("android11", INSTALL),
    ("android11", "pm grant --user 10 ru.bz3x.assistant"),
    ("android11", "am start -W --user 10 -n ru.bz3x.assistant/.MainActivity"),
    ("android11", "cmd deviceidle whitelist +ru.yandex.music"),
    ("android11", "pm grant --user 10 ru.yandex.yandexnavi"),
    ("android11", "reboot"),
    ("android14", "settings --user 10 put system system_locales"),
    ("android14", INSTALL),
    ("android14", "pm grant --user 10 ru.bz3x.assistant"),
    ("android14", "reboot"),
    ("android14", "appops set --user 10 ru.bz3x.assistant"),
    ("android14", "pm grant --user 10 ru.yandex.yandexnavi android.permission.POST_NOTIFICATIONS"),
    ("android14", "cmd deviceidle whitelist +ru.yandex.yandexnavi"),
]


@pytest.mark.parametrize(("profile", "cut"), CUTS)
def test_cable_pulled_then_second_press_finishes(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str, cut: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.lose_link_before = cut
    assert press(tmp_path) == 2
    report = stopped(bundle)
    assert "нажмите кнопку ещё раз" in report.lower()
    car.lose_link_before = None
    car.link_lost = False
    finish(bundle, tmp_path, car, profile)


@pytest.mark.parametrize("profile", PROFILES)
def test_cable_pulled_right_after_install_commit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Пакет уже встал, но проверить его не успели: повтор принимает его без второй установки."""
    car = make_car(profile)
    attach(monkeypatch, car)

    def cut_after(target: FakeCar) -> None:
        target.lose_link_at = len(target.log) + 1

    # Помощник уже поставил ассистента и убрал за собой временные файлы; связь рвётся
    # на следующем шаге (проверка установленного), пакет остаётся на машине.
    car.hooks.append((f"rm -f {HELPER_DEX}", cut_after))
    assert press(tmp_path) == 2
    stopped(bundle)
    assert installed(car, ASSISTANT)
    car.lose_link_at = None
    car.link_lost = False
    car.log.clear()
    finish(bundle, tmp_path, car, profile)
    installs = [cmd for cmd in car.log if cmd[0] == "env" and "install" in cmd]
    assert len(installs) == 2, "повтор ставит навигатор и музыку, ассистента второй раз нет"


# --- сон и перезагрузки -----------------------------------------------------------------


@pytest.mark.parametrize("profile", PROFILES)
def test_screen_off_pauses_and_wake_resumes(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)

    def fall_asleep(target: FakeCar) -> None:
        target.wakefulness = "Asleep"

    car.hooks.append(("pm grant --user 10 ru.bz3x.assistant", fall_asleep))
    assert press(tmp_path) == 2
    assert "засыпает" in stopped(bundle)
    assert_session_closed(car)
    car.wakefulness = "Awake"
    report = finish(bundle, tmp_path, car, profile)
    assert "Дописано после паузы" in report


@pytest.mark.parametrize("profile", PROFILES)
def test_suspend_to_ram_drops_link_and_resume_finishes(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """STR: магнитола засыпает вместе с USB; после пробуждения процессы и настройки те же."""
    car = make_car(profile)
    attach(monkeypatch, car)

    def suspend(target: FakeCar) -> None:
        target.wakefulness = "Asleep"
        target.link_lost = True

    car.hooks.append(("appops set --user 10 ru.yandex.music", suspend))
    assert press(tmp_path) == 2
    stopped(bundle)
    car.wakefulness = "Awake"
    car.link_lost = False
    finish(bundle, tmp_path, car, profile)
    assert car.boots == 1, "сон не перезагрузка: перезагрузила только проверка"


@pytest.mark.parametrize("profile", PROFILES)
def test_unexpected_reboot_mid_module(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)

    def power_glitch(target: FakeCar) -> None:
        target.reboot()
        target.link_lost = True

    car.hooks.append(("cmd deviceidle whitelist +ru.bz3x.assistant", power_glitch))
    assert press(tmp_path) == 2
    stopped(bundle)
    assert car.config_locale == RUSSIAN, "язык применился при самопроизвольной перезагрузке"
    car.link_lost = False
    finish(bundle, tmp_path, car, profile)
    assert car.boots == 2


@pytest.mark.parametrize("profile", PROFILES)
def test_car_does_not_come_back_after_reboot(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.lose_link_before = "wait-for-device"
    assert press(tmp_path) == 2
    assert "Проверка после перезагрузки не выполнена" in stopped(bundle)
    car.lose_link_before = None
    car.link_lost = False
    car.log.clear()
    report = finish(bundle, tmp_path, car, profile)
    assert "Перезагрузка: не нужна" in report
    assert "Проверка записанного раньше:\n  Все записанные шаги на месте." in report
    assert set(car.writes()) <= SESSION_WRITES, "повтор ничего не пишет"


@pytest.mark.parametrize("profile", PROFILES)
def test_declined_reboot_then_second_press_reboots(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Без перезагрузки язык не применён: повторное нажатие без записей всё же перезагружает."""
    car = make_car(profile)
    attach(monkeypatch, car)
    assert press(tmp_path, "--no-reboot") == 0
    assert car.boots == 0
    assert "Язык экрана сменится после перезапуска магнитолы" in last_report(bundle)
    assert car.config_locale != RUSSIAN
    car.log.clear()
    report = finish(bundle, tmp_path, car, profile)
    assert car.boots == 1
    assert "Перезагрузка: выполнена" in report
    # Перед перезагрузкой appops сохраняются на диск: состояние машины это не меняет.
    assert set(car.writes()) <= SESSION_WRITES | {("reboot",), ("appops", "write-settings")}


@pytest.mark.parametrize("profile", PROFILES)
def test_idempotent_second_press(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    assert press(tmp_path) == 0
    assert_complete(car, profile)
    car.log.clear()
    report = finish(bundle, tmp_path, car, profile)
    assert set(car.writes()) <= SESSION_WRITES
    assert car.boots == 1
    assert report.count("менять нечего") == 4, "приборка только смотрит: шагов у неё нет"
    assert car.writes() == [], "нажатие без изменений не пишет в машину ничего"


# --- откат ------------------------------------------------------------------------------


@pytest.mark.parametrize("profile", PROFILES)
def test_systemui_restarted_once_does_not_stop_visit(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    """Один перезапуск интерфейса: процесс поднялся и держится, визит идёт до конца."""
    car = make_car(profile)
    attach(monkeypatch, car)
    car.hooks.append((INSTALL, lambda target: target.restart("com.android.systemui")))
    assert press(tmp_path) == 0
    assert_complete(car, profile)


@pytest.mark.parametrize("profile", PROFILES)
def test_systemui_crashing_twice_rolls_back_module(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)

    def crash(target: FakeCar) -> None:
        target.restart("com.android.systemui")

    def crash_loop(target: FakeCar) -> None:
        crash(target)
        target.hooks += [("pidof com.android.systemui", crash)] * 2

    # SystemUI падает по кругу сразу после установки ассистента (пробный шаг модуля).
    car.hooks.append((INSTALL, crash_loop))
    assert press(tmp_path) == 2
    report = stopped(bundle)
    assert "откат выполнен" in report
    assert "процесс com.android.systemui перезапускался 2 раза" in report
    assert not installed(car, ASSISTANT), "модуль с ассистентом откатился целиком"
    assert car.locale(DRIVER) == RUSSIAN, "модуль 1 записан раньше и не тронут"
    assert_session_closed(car)
    finish(bundle, tmp_path, car, profile)


@pytest.mark.parametrize("profile", PROFILES)
def test_corrupted_transfer_rolls_back_and_retry_finishes(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.corrupt_push = {"base.apk"}
    assert press(tmp_path) == 2
    report = stopped(bundle)
    assert "SHA-256" in report
    assert not installed(car, ASSISTANT)
    assert_session_closed(car)
    car.corrupt_push = set()
    finish(bundle, tmp_path, car, profile)


@pytest.mark.parametrize("profile", PROFILES)
def test_hung_adb_command_pauses_then_resumes(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.timeout = {INSTALL}
    assert press(tmp_path) == 2
    stopped(bundle)
    car.timeout = set()
    finish(bundle, tmp_path, car, profile)


# --- отказы прав ------------------------------------------------------------------------


@pytest.mark.parametrize("profile", PROFILES)
def test_refused_optional_steps_are_skipped(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.fail["pm grant"] = f"Exception occurred while executing 'grant':\n{DENIED}"
    car.fail["appops set"] = DENIED
    car.fail["cmd deviceidle whitelist +"] = DENIED
    assert press(tmp_path) == 0
    report = last_report(bundle)
    assert "ИТОГ: готово. Пропущенное перечислено выше с причиной." in report
    for package in (ASSISTANT, NAVI, MUSIC):
        state = car.packages[package][DRIVER]
        assert state.installed
        assert not any(state.granted.values()), package
        assert not state.appops, package
        assert package not in car.deviceidle
    assert car.config_locale == RUSSIAN
    assert_session_closed(car)


@pytest.mark.parametrize("profile", PROFILES)
def test_hide_refused_falls_back_to_disable_user(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.fail["pm hide"] = f"Error: {DENIED}"
    assert press(tmp_path) == 0
    hidden = car.packages[HIDDEN][DRIVER]
    assert not hidden.hidden
    assert hidden.enabled == 3, "отключён для водителя запасным путём"
    assert car.packages[HIDDEN][0].enabled == 0, "у системного пользователя не тронут"
    assert "Все записанные шаги на месте." in last_report(bundle)


@pytest.mark.parametrize("profile", PROFILES)
def test_hide_and_disable_refused_is_skipped(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.fail["pm hide"] = f"Error: {DENIED}"
    car.fail["pm disable-user"] = f"Error: {DENIED}"
    assert press(tmp_path) == 0
    hidden = car.packages[HIDDEN][DRIVER]
    assert not hidden.hidden
    assert hidden.enabled == 0
    report = last_report(bundle)
    assert "пропущен: скрыть приложение com.example.music" in report
    assert car.config_locale == RUSSIAN


@pytest.mark.parametrize("profile", PROFILES)
def test_refused_locale_write_stops_before_other_modules(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    car.fail["settings --user 10 put system system_locales"] = DENIED
    assert press(tmp_path) == 2
    report = stopped(bundle)
    assert "откат выполнен" in report
    assert car.locale(DRIVER) != RUSSIAN
    assert not car.packages[HIDDEN][DRIVER].hidden
    for package in (ASSISTANT, NAVI, MUSIC):
        assert not installed(car, package)
    assert_session_closed(car)


@pytest.mark.parametrize("profile", PROFILES)
def test_refused_install_rolls_back_module(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    # Магнитола отклоняет программную установку: помощник печатает FAILURE code=2.
    car.install_disabled = True
    assert press(tmp_path) == 2
    report = stopped(bundle)
    assert "откат выполнен" in report
    assert car.locale(DRIVER) == RUSSIAN
    for package in (ASSISTANT, NAVI, MUSIC):
        assert not installed(car, package)
    assert_session_closed(car)


# --- место и файлы ----------------------------------------------------------------------


@pytest.mark.parametrize("profile", PROFILES)
def test_low_data_space_blocks_installs_only(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile, data_free_kib=5 * 1024**2)
    attach(monkeypatch, car)
    assert press(tmp_path) == 1
    report = last_report(bundle)
    assert "ИТОГ: записано не всё: " in report
    assert "/data" in report
    assert car.config_locale == RUSSIAN, "модуль 1 места не требует"
    for package in (ASSISTANT, NAVI, MUSIC):
        assert not installed(car, package)
    assert not [cmd for cmd in car.log if cmd[0] == "push"], "на машину не залит ни один файл"
    assert_session_closed(car)


@pytest.mark.parametrize("profile", PROFILES)
def test_damaged_catalog_file_is_left_out(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    (apk,) = (tmp_path / "bundle" / "offline_repo" / "apps" / NAVI).glob("*/base.apk")
    data = bytearray(apk.read_bytes())
    data[-1] ^= 0xFF
    apk.write_bytes(bytes(data))
    car = make_car(profile)
    attach(monkeypatch, car)
    assert press(tmp_path) == 1
    report = last_report(bundle)
    assert f"{NAVI} не будет установлен" in report
    assert f"ИТОГ: записано не всё: {NAVI}: файлы в каталоге повреждены." in report
    assert not installed(car, NAVI)
    assert installed(car, MUSIC)
    assert installed(car, ASSISTANT)


@pytest.mark.parametrize("profile", PROFILES)
def test_dry_run_on_both_profiles_writes_nothing(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    attach(monkeypatch, car)
    assert main(["run", "--dry-run", "--answers", answers(tmp_path)]) == 0
    assert car.writes() == []
    assert visits(bundle) == 0
    assert "ИТОГ: сухой прогон закончен, в машину ничего не записано." in last_report(bundle)


# --- полный откат -----------------------------------------------------------------------


def snapshot(car: FakeCar) -> tuple[object, ...]:
    """Состояние, которое пишет кнопка 3: настройки, пакеты по пользователям, deviceidle."""

    def package_state(state: PackageState) -> tuple[object, ...]:
        granted = frozenset(name for name, on in state.granted.items() if on)
        appops = frozenset((op, mode) for op, mode in state.appops.items() if mode != "default")
        return state.installed, state.hidden, state.enabled, granted, appops

    settings = {key: value for key, value in car.settings.items() if key != STAY_ON}
    packages = {
        name: {user: package_state(state) for user, state in package.items()}
        for name, package in car.packages.items()
    }
    idle = {name: frozenset(kinds) for name, kinds in car.deviceidle.items()}
    return settings, packages, idle


@pytest.mark.parametrize("profile", PROFILES)
def test_full_rollback_returns_factory_state(
    bundle: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, profile: str
) -> None:
    car = make_car(profile)
    factory = snapshot(car)
    attach(monkeypatch, car)
    assert press(tmp_path) == 0
    assert snapshot(car) != factory
    (vehicle_dir,) = (bundle / "vehicles").iterdir()
    runs = list_runs(vehicle_dir)
    modules = [load_run(directory)[1].module for directory in runs]
    assert modules == ["localization.center", "voice", "apps", "autonomy"], (
        "приборке нечего записать"
    )
    zone_before = "Asia/Shanghai"
    assert car.props["persist.sys.timezone"] == "Europe/Moscow"
    for directory in reversed(runs):
        assert main(["loc", "rollback", "--run", directory.name, "--yes"]) == 0, directory
    assert snapshot(car) == factory, "после отката всех прогонов машина как с завода"
    assert car.props["persist.sys.timezone"] == zone_before, "часовой пояс вернулся"
    assert_session_closed(car)
