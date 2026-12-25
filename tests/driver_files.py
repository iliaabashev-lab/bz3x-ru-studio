"""Папка переноса с inf-файлами драйверов: коды USB внутри, как у настоящих пакетов."""

from __future__ import annotations

from pathlib import Path

from bz3x_studio.car import windows_drivers as drivers


def lay_out(root: Path, *, android: bool = True) -> None:
    for package in drivers.PACKAGES:
        if package.key == "android" and not android:
            continue
        folder = package.path(root)
        folder.mkdir(parents=True, exist_ok=True)
        text = "[Version]\n" + "".join(f"USB\\{item}\n" for item in package.hardware_ids)
        for inf in package.infs:
            (folder / inf).write_text(text, encoding="ascii")
