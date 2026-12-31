import secrets
from fastapi import Header, HTTPException
from cryptography.fernet import Fernet, InvalidToken
from .config import settings

def require_admin(authorization: str | None = Header(default=None)):
    expected = f"Bearer {settings.admin_api_token}"
    if not authorization or not secrets.compare_digest(authorization, expected):
        raise HTTPException(status_code=401, detail="unauthorized")

def encrypt_secret(value: str) -> str:
    if not settings.fernet_key:
        raise RuntimeError("FERNET_KEY is not configured; refusing to store a portal secret")
    return Fernet(settings.fernet_key.encode()).encrypt(value.encode()).decode()

def decrypt_secret(value: str) -> str:
    if not settings.fernet_key:
        raise RuntimeError("FERNET_KEY is not configured")
    try:
        return Fernet(settings.fernet_key.encode()).decrypt(value.encode()).decode()
    except InvalidToken as exc:
        raise RuntimeError("credential decryption failed") from exc
