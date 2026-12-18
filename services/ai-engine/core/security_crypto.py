"""Fernet encryption for BYOK / platform API keys.

Plaintext keys never leave this service. Java only ever receives ciphertext plus a
masked key_hint and must never log the raw key.
"""
from __future__ import annotations

import logging

from cryptography.fernet import Fernet, InvalidToken

from core.config import settings

logger = logging.getLogger(__name__)

_raw_key = settings.fernet_key.strip()
if not _raw_key:
    _raw_key = Fernet.generate_key().decode("utf-8")
    logger.warning("AI_PROFILE_ENCRYPTION_KEY is not set; using an ephemeral in-memory key")
_fernet = Fernet(_raw_key.encode("utf-8"))


def seal(plaintext: str) -> str:
    if plaintext is None or plaintext == "":
        raise ValueError("plaintext must not be empty")
    return _fernet.encrypt(plaintext.encode("utf-8")).decode("utf-8")


def open_secret(ciphertext: str) -> str:
    try:
        return _fernet.decrypt(ciphertext.encode("utf-8")).decode("utf-8")
    except InvalidToken as exc:
        raise ValueError("unable to decrypt ciphertext") from exc


def key_hint(plaintext: str) -> str:
    """Masked display hint, e.g. ``sk-***8f2a``."""
    if not plaintext:
        return ""
    if len(plaintext) <= 8:
        return "***"
    return f"{plaintext[:3]}***{plaintext[-4:]}"
