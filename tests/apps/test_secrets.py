"""Ключ облака ассистента в папке переноса: чтение, SHA-256, выдача исполнителю."""

from __future__ import annotations

from pathlib import Path

from bz3x_studio.apps.secrets import TOKEN_FILE, read_token, secret_resolver, token_sha256
from bz3x_studio.contracts.common import sha256_hex


def test_missing_or_empty_token_is_none(tmp_path: Path) -> None:
    assert read_token(tmp_path) is None
    assert token_sha256(tmp_path) is None
    (tmp_path / TOKEN_FILE).write_text("  \n", encoding="utf-8")
    assert read_token(tmp_path) is None


def test_token_is_trimmed_hashed_and_resolved_by_name(tmp_path: Path) -> None:
    (tmp_path / TOKEN_FILE).write_text("﻿abc-123-token\r\n", encoding="utf-8")
    assert read_token(tmp_path) == "abc-123-token"
    assert token_sha256(tmp_path) == sha256_hex(b"abc-123-token")
    lookup = secret_resolver(tmp_path)
    assert lookup("toy_token") == "abc-123-token"
    assert lookup("other") is None
