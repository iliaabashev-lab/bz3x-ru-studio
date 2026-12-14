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
