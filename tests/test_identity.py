from __future__ import annotations

import pytest

from bz3x_studio.identity import (
    VEHICLE_KEY_RE,
    InvalidVinError,
    mask_vin,
    normalize_vin,
    vehicle_key_for_vin,
    vin_check_digit,
    vin_check_digit_ok,
)
from tests.conftest import VIN_A, VIN_B


def test_check_digit_of_public_example() -> None:
    # Пример из стандарта ISO 3779 / FMVSS 115: контрольная цифра X.
    assert vin_check_digit("1M8GDM9AXKP042788") == "X"
    assert vin_check_digit_ok("1M8GDM9AXKP042788")


def test_wrong_check_digit_is_detected() -> None:
    broken = VIN_A[:8] + ("1" if VIN_A[8] != "1" else "2") + VIN_A[9:]
    assert not vin_check_digit_ok(broken)


@pytest.mark.parametrize(
    "raw",
    [
        VIN_A.lower(),
        f"  {VIN_A[:5]}-{VIN_A[5:]} ",
        # Оператор набрал часть VIN на русской раскладке: Т, Е, С и Х кириллические.
        VIN_A.replace("X", "Х").replace("B", "В"),
    ],
)
def test_normalize_vin(raw: str) -> None:
    assert normalize_vin(raw) == VIN_A


@pytest.mark.parametrize("raw", ["", "SHORT", "LZZBZ3XRISG000001", "LZZBZ3XROSG000001", "Ж" * 17])
def test_invalid_vin_rejected(raw: str) -> None:
    with pytest.raises(InvalidVinError):
        normalize_vin(raw)


def test_vehicle_key_is_stable_and_unique() -> None:
    key = vehicle_key_for_vin(VIN_A)
    assert VEHICLE_KEY_RE.fullmatch(key)
    assert key == vehicle_key_for_vin(VIN_A.lower())
    assert key != vehicle_key_for_vin(VIN_B)
    assert VIN_A not in key


def test_mask_vin_hides_middle() -> None:
    masked = mask_vin(VIN_A)
    assert masked.startswith(VIN_A[:3])
    assert masked.endswith(VIN_A[-4:])
    assert masked.count("*") == 10
