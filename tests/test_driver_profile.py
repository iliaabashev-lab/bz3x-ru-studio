"""Гость на экране, а войти в профиль водителя с экрана нельзя: переключение через adb."""

from __future__ import annotations

import pytest

from bz3x_studio.car.driver_profile import DriverProfileError, ensure_driver_profile
from tests.fake_car import FakeCar, FakeUser


def _guest_car(**changes: object) -> FakeCar:
    users = [
        FakeUser(0, "System", "813"),
        FakeUser(11, "Driver", "412"),
        FakeUser(12, "Guest", "114"),
    ]
    car = FakeCar(current_user=12, users=users)
    for key, value in changes.items():
        setattr(car, key, value)
    return car


def _run(car: FakeCar, **kwargs: object) -> object:
    return ensure_driver_profile(car, sleep=car.sleep, notify=lambda _text: None, **kwargs)  # type: ignore[arg-type]


def test_driver_on_screen_nothing_changes() -> None:
    car = FakeCar()
    result = _run(car)
    assert result.user_id == 11  # type: ignore[attr-defined]
    assert result.switched_from is None  # type: ignore[attr-defined]
    assert car.writes() == []


def test_guest_switched_to_driver() -> None:
    car = _guest_car()
    result = _run(car)
    assert car.current_user == 11
    assert result.switched_from == 12  # type: ignore[attr-defined]
    assert ("am", "switch-user", "11") in car.log


def test_dry_run_only_tells() -> None:
    car = _guest_car()
    result = _run(car, switch=False)
    assert car.current_user == 12
    assert car.writes() == []
    assert "переключит" in result.lines[0]  # type: ignore[attr-defined]


def test_password_stops_before_switch() -> None:
    car = _guest_car()
    car.users[1].credential = True
    with pytest.raises(DriverProfileError, match="пароль Android"):
        _run(car)
    assert car.current_user == 12
    assert car.writes() == []


def test_car_returns_guest_stops() -> None:
    car = _guest_car(revert_switch=True)
    with pytest.raises(DriverProfileError, match="вернула на экран"):
        _run(car)


def test_unknown_lock_state_still_switches_and_stops_on_lock_screen() -> None:
    """dumpsys lock_settings не читается: переключение пробуется, экран блокировки — стоп."""
    car = _guest_car(lock_settings_dump=False)
    result = _run(car)
    assert result.user_id == 11  # type: ignore[attr-defined]
    locked = _guest_car(lock_settings_dump=False)
    locked.users[1].credential = True
    with pytest.raises(DriverProfileError, match="экраном блокировки"):
        _run(locked)


def test_lock_settings_reads_only_user_state_section() -> None:
    """Регрессия аудита: строка «User 11» из другого раздела дампа не принимается за блок."""
    from bz3x_studio.car.driver_profile import lock_credential

    dump = (
        "Storage:\n  User 11\n    CredentialType: 2\n\n"
        "User State:\n  User 11\n    SID: 0\n    CredentialType: None\n"
    )

    def shell(args: object) -> object:
        from bz3x_studio.twin.runner import CommandResult

        return CommandResult(tuple(args), 0, dump, "")  # type: ignore[arg-type]

    assert lock_credential(shell, 11) is False  # type: ignore[arg-type]


def test_locked_driver_on_screen_stops() -> None:
    """Регрессия аудита: водитель на экране блокировки (пароль после загрузки) — не успех."""
    car = FakeCar()
    next(user for user in car.users if user.user_id == 11).credential = True
    with pytest.raises(DriverProfileError, match="экране блокировки"):
        _run(car)
    with pytest.raises(DriverProfileError, match="экране блокировки"):
        _run(car, preferred=11)


def test_transient_answer_after_switch_is_tolerated(monkeypatch: pytest.MonkeyPatch) -> None:
    """Регрессия аудита: am get-current-user ответил не числом сразу после смены профиля."""
    from bz3x_studio.car import driver_profile
    from bz3x_studio.orchestrator.actions import ActionError

    car = _guest_car()
    real = driver_profile._current
    hiccups = [1]

    def current(shell: object) -> int:
        if car.current_user == 11 and hiccups:
            hiccups.pop()
            raise ActionError("am get-current-user ответил ''")
        return real(shell)  # type: ignore[arg-type]

    monkeypatch.setattr(driver_profile, "_current", current)
    result = _run(car)
    assert result.user_id == 11  # type: ignore[attr-defined]
    assert not hiccups, "сбой случился и был пережит"


def test_several_profiles_is_not_fixable_by_enter() -> None:
    users = [
        FakeUser(0, "System", "813"),
        FakeUser(11, "Anna", "410"),
        FakeUser(13, "Boris", "410"),
        FakeUser(12, "Guest", "114"),
    ]
    car = FakeCar(current_user=12, users=users)
    with pytest.raises(DriverProfileError, match="--driver-user") as caught:
        _run(car)
    assert caught.value.fixable is False
