"""Модуль 4: клавиатура с русской раскладкой ставится, включается и откатывается."""

from __future__ import annotations

from pathlib import Path

from bz3x_studio.contracts.rollback_manifest import InstallPackage, SettingPut
from bz3x_studio.modules.apps import plan_apps, read_apps_state
from bz3x_studio.modules.keyboard import (
    DEFAULT_KEY,
    ENABLED_KEY,
    KEYBOARD_IMES,
    ImeState,
    keyboard_steps,
)
from bz3x_studio.modules.packages import SecureSetting
from bz3x_studio.orchestrator.actions import ActionContext, ime_ids, verify_action
from tests.apk_builder import build_apk
from tests.fake_car import FakeCar
from tests.modules.test_modules import profile_of, repo_with, run

HELI = "helium314.keyboard"
HELI_IME = KEYBOARD_IMES[HELI]
CAR_IME = "com.google.android.apps.automotive.inputmethod/.InputMethodService"
VOICE_IME = (
    "com.google.android.carassistant/com.google.android.voicesearch.ime.VoiceInputMethodService"
)
DRIVER = 10


def heli_apk() -> bytes:
    return build_apk(
        HELI,
        4201,
        abis=("arm64-v8a", "armeabi-v7a", "x86", "x86_64"),
        min_sdk=21,
        target_sdk=37,
        permissions=("android.permission.READ_CONTACTS", "android.permission.VIBRATE"),
    )


def car_without_russian() -> FakeCar:
    """Как двойник AAOS 11: только автомобильная клавиатура Google и голосовой ввод."""
    car = FakeCar.android11()
    car.imes = (CAR_IME, VOICE_IME)
    car.settings[("secure", DRIVER, ENABLED_KEY)] = f"{CAR_IME}:{VOICE_IME}"
    car.settings[("secure", DRIVER, DEFAULT_KEY)] = CAR_IME
    return car


def test_keyboard_installed_enabled_default_and_rolled_back(tmp_path: Path) -> None:
    car = car_without_russian()
    repo, catalog = repo_with(tmp_path, (heli_apk(), False))
    profile = profile_of(car)
    assert profile.head_unit is not None
    assert profile.head_unit.cyrillic_ime is False
    apps = catalog.regular
    plan = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    ids = [step.step_id for step in plan.steps]
    assert (
        ids.index("app-01-install")
        < ids.index("app-01-ime-enable")
        < ids.index("app-01-ime-default")
    ), "служба ввода включается после установки, по умолчанию после включения"
    enable = next(s.action for s in plan.steps if s.step_id == "app-01-ime-enable")
    assert isinstance(enable, SettingPut)
    assert enable.value == f"{CAR_IME}:{VOICE_IME}:{HELI_IME}", "чужие клавиатуры остаются"
    assert any("HeliBoard" in note for note in plan.notes)

    assert run(car, plan, profile, repo, tmp_path).outcome == "applied"
    assert car.packages[HELI][DRIVER].installed
    assert car.settings[("secure", DRIVER, DEFAULT_KEY)] == HELI_IME
    assert HELI_IME in car.settings[("secure", DRIVER, ENABLED_KEY)]

    again = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    assert again.steps == (), "повторный визит ничего не пишет"

    car2 = car_without_russian()
    plan2 = plan_apps(profile, read_apps_state(car2, profile, apps), apps, sdk=30, can_hash=True)
    run(car2, plan2, profile, repo, tmp_path / "second", rollback=True)
    assert car2.settings[("secure", DRIVER, DEFAULT_KEY)] == CAR_IME
    assert car2.settings[("secure", DRIVER, ENABLED_KEY)] == f"{CAR_IME}:{VOICE_IME}"
    heli = car2.packages[HELI].get(DRIVER) if HELI in car2.packages else None
    assert heli is None or not heli.installed, "откат удаляет клавиатуру"


def test_keyboard_not_installed_when_driver_has_russian(tmp_path: Path) -> None:
    car = FakeCar.android11()  # AOSP LatinIME с русской раскладкой
    _repo, catalog = repo_with(tmp_path, (heli_apk(), False))
    profile = profile_of(car)
    apps = catalog.regular
    plan = plan_apps(profile, read_apps_state(car, profile, apps), apps, sdk=30, can_hash=True)
    assert not any(isinstance(step.action, InstallPackage) for step in plan.steps)
    assert any("уже есть клавиатура с русской раскладкой" in note for note in plan.notes)
    assert car.writes() == []


def test_unreadable_settings_give_manual_hint() -> None:
    steps, notes = keyboard_steps(
        HELI_IME, ImeState(), driver=DRIVER, module="apps", prefix="app-01"
    )
    assert steps == []
    assert "вручную" in notes[0]


def test_already_enabled_with_subtypes_is_not_enabled_twice() -> None:
    state = ImeState(
        enabled=SecureSetting(
            True, f"{CAR_IME};-921088104:helium314.keyboard/helium314.keyboard.latin.LatinIME;12"
        ),
        default=SecureSetting(True, HELI_IME),
    )
    steps, notes = keyboard_steps(HELI_IME, state, driver=DRIVER, module="apps", prefix="app-01")
    assert steps == []
    assert notes == []
    assert ime_ids("a/.B;1;2:c/d.E") == {"a/a.B", "c/d.E"}
    assert ime_ids(None) == set()


def test_broken_default_value_is_replaced() -> None:
    state = ImeState(enabled=SecureSetting(True, HELI_IME), default=SecureSetting(True, "мусор"))
    steps, _notes = keyboard_steps(HELI_IME, state, driver=DRIVER, module="apps", prefix="p")
    assert [step.step_id for step in steps] == ["p-ime-default"]


def test_subtypes_added_by_android_do_not_break_verification() -> None:
    """После перезагрузки Android дописывает подтипы: запись считается сохранившейся."""
    car = car_without_russian()
    put = SettingPut(
        namespace="secure", key=ENABLED_KEY, user_id=DRIVER, value=f"{CAR_IME}:{HELI_IME}"
    )
    car.settings[("secure", DRIVER, ENABLED_KEY)] = f"{HELI_IME};-1508212530;1100:{CAR_IME}"
    assert verify_action(ActionContext(car), put) is None
    car.settings[("secure", DRIVER, ENABLED_KEY)] = CAR_IME
    assert verify_action(ActionContext(car), put) is not None, "клавиатура пропала: расхождение"
    other = SettingPut(namespace="secure", key=DEFAULT_KEY, user_id=DRIVER, value=HELI_IME)
    car.settings[("secure", DRIVER, DEFAULT_KEY)] = f"{HELI_IME};1"
    assert verify_action(ActionContext(car), other) is not None, "прочие настройки строго"
