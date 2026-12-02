"""Android crypto adapter: Chaquopy Java bridge to Kotlin CryptoBridge.

No pip dependencies. The Kotlin object implements the exact OpenSSL /
CryptoJS passphrase format used by the desktop crypto_secret.py:
    AES-256-CBC + MD5 EVP_BytesToKey + "Salted__" prefix.
"""

import json

try:
    from com.idea2realSoft.NPUAgent import CryptoBridge
except Exception as exc:  # desktop smoke tests without Chaquopy
    CryptoBridge = None
    _IMPORT_ERROR = repr(exc)
else:
    _IMPORT_ERROR = ""


def probe() -> str:
    """Verify the Java bridge and report the crypto provider."""
    if CryptoBridge is None:
        return json.dumps(
            {"ok": False, "error": "Java bridge unavailable: " + _IMPORT_ERROR},
            ensure_ascii=False,
        )
    try:
        return json.dumps(
            {"ok": True, "detail": str(CryptoBridge.probe())}, ensure_ascii=False
        )
    except Exception as exc:
        return json.dumps({"ok": False, "error": repr(exc)}, ensure_ascii=False)


def encrypt(text: str, key: str) -> str:
    """Return a Base64 Salted__ ciphertext (delegated to javax.crypto)."""
    return str(CryptoBridge.encrypt(str(text), str(key)))


def decrypt(cipher: str, key: str) -> str:
    """Decrypt a Base64 Salted__ ciphertext (delegated to javax.crypto)."""
    return str(CryptoBridge.decrypt(str(cipher), str(key)))


def run(action: str, value: str, key: str) -> str:
    """JSON-returning entry point used by the `crypto` tool's python_probe."""
    try:
        if CryptoBridge is None:
            raise RuntimeError("Java bridge unavailable: " + _IMPORT_ERROR)
        action = str(action).strip().lower()
        if action == "encrypt":
            result = encrypt(value, key)
        elif action == "decrypt":
            result = decrypt(value, key)
        elif action == "probe":
            result = str(CryptoBridge.probe())
        else:
            raise ValueError("action must be encrypt/decrypt/probe")
        return json.dumps(
            {"ok": True, "action": action, "result": result}, ensure_ascii=False
        )
    except Exception as exc:
        return json.dumps(
            {"ok": False, "action": str(action), "error": str(exc)}, ensure_ascii=False
        )
