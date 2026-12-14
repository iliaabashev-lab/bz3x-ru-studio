"""Консоль Windows: QuickEdit снимается, Ctrl+C даёт понятный выход вместо трассировки."""

from __future__ import annotations

import argparse

import pytest

from bz3x_studio import cli
from bz3x_studio.winconsole import (
    ENABLE_EXTENDED_FLAGS,
    ENABLE_QUICK_EDIT_MODE,
    disable_quick_edit,
    without_quick_edit,
)


def test_quick_edit_bit_removed_and_others_kept() -> None:
    mode = 0x01F7  # типичный режим cmd: QuickEdit, вставка, эхо, строковый ввод
    changed = without_quick_edit(mode)
    assert not changed & ENABLE_QUICK_EDIT_MODE
    assert changed & ENABLE_EXTENDED_FLAGS
    assert changed | ENABLE_QUICK_EDIT_MODE == mode | ENABLE_EXTENDED_FLAGS


def test_no_console_is_not_an_error() -> None:
    """Под pytest ввод не из консоли: ничего не меняется и не падает (на Windows живой API)."""
    assert disable_quick_edit() is False


def test_ctrl_c_prints_hint_instead_of_traceback(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    def interrupted(_args: argparse.Namespace) -> int:
        raise KeyboardInterrupt

    parser = cli.build_parser()
    real = parser.parse_args

    def parse(argv: list[str] | None = None) -> argparse.Namespace:
        args = real(argv)
        args.handler = interrupted
        return args

    monkeypatch.setattr(cli, "build_parser", lambda: parser)
    monkeypatch.setattr(parser, "parse_args", parse)
    assert cli.main(["car", "check"]) == 130
    assert "Остановлено оператором (Ctrl+C)" in capsys.readouterr().out
