from __future__ import annotations

from pathlib import Path, PureWindowsPath

import pytest

from bz3x_studio.identity import vehicle_key_for_vin
from bz3x_studio.paths import (
    APP_DIR_NAME,
    ENV_DATA_ROOT,
    ENV_OFFLINE_REPO,
    DataLayout,
    UnsafePathError,
    candidate_roots,
    is_transport_safe,
    resolve_data_root,
)
from tests.conftest import VIN_A


@pytest.mark.parametrize(
    ("path", "safe"),
    [
        (r"C:\Users\ivan\AppData\Local\bz3x-ru-studio", True),
        ("/Users/ivan/.bz3x-ru-studio", True),
        (r"C:\Users\RUNNER~1\AppData\Local\Temp\h0", True),
        (r"C:\Users\Иван\AppData\Local\bz3x-ru-studio", False),
        (r"C:\Users\Ivan Petrov\AppData\Local\bz3x-ru-studio", False),
        ("C:\\" + "a" * 120, False),
        ("", False),
    ],
)
def test_transport_safe(path: str, safe: bool) -> None:
    assert is_transport_safe(path) is safe


def test_windows_candidates_fall_back_to_system_drive() -> None:
    env = {"LOCALAPPDATA": r"C:\Users\Иван\AppData\Local", "SystemDrive": "D:"}
    roots = candidate_roots(env, "win32")
    assert roots == [
        PureWindowsPath(r"C:\Users\Иван\AppData\Local") / APP_DIR_NAME,
        PureWindowsPath(r"D:\bz3x-studio"),
    ]
    assert not is_transport_safe(roots[0])
    assert is_transport_safe(roots[1])


def test_macos_has_shared_fallback_linux_does_not() -> None:
    mac = candidate_roots({"HOME": "/Users/ivan"}, "darwin")
    assert [str(p) for p in mac] == ["/Users/ivan/.bz3x-ru-studio", "/Users/Shared/bz3x-ru-studio"]
    linux = candidate_roots({"HOME": "/home/ivan"}, "linux")
    assert [str(p) for p in linux] == ["/home/ivan/.bz3x-ru-studio"]


def test_override_wins(data_home: Path) -> None:
    root = resolve_data_root({ENV_DATA_ROOT: str(data_home / "d")})
    assert root == data_home / "d"
    assert root.is_dir()


def test_no_safe_root_raises() -> None:
    with pytest.raises(UnsafePathError, match=ENV_DATA_ROOT):
        resolve_data_root({ENV_DATA_ROOT: "/home/иван/данные"}, "linux")


def test_layout(data_home: Path) -> None:
    layout = DataLayout.discover(
        {ENV_DATA_ROOT: str(data_home), ENV_OFFLINE_REPO: str(data_home / "r")}
    )
    layout.ensure()
    assert layout.offline_repo == data_home / "r"
    assert layout.registry_db.parent == data_home
    key = vehicle_key_for_vin(VIN_A)
    assert layout.vehicle_dir(key) == data_home / "vehicles" / key
    with pytest.raises(ValueError, match="ключ"):
        layout.vehicle_dir("../../etc")
