import json

from core import security_crypto


def test_fernet_roundtrip_and_hint_masking():
    plaintext = "sk-test-abcd1234"
    ciphertext = security_crypto.seal(plaintext)
    assert ciphertext != plaintext
    assert security_crypto.open_secret(ciphertext) == plaintext
    assert security_crypto.key_hint(plaintext) == "sk-***1234"
    assert security_crypto.key_hint("short") == "***"


def test_seal_key_endpoint_never_echoes_plaintext(client, signed):
    payload = {"api_key": "sk-test-abcd1234", "provider": "deepseek"}
    body = json.dumps(payload, ensure_ascii=False)
    headers = signed("POST", "/internal/v1/crypto/seal-key", body)
    headers["Content-Type"] = "application/json"

    response = client.post("/internal/v1/crypto/seal-key", content=body, headers=headers)

    assert response.status_code == 200
    data = response.json()
    assert data["key_hint"] == "sk-***1234"
    assert "sk-test-abcd1234" not in json.dumps(data, ensure_ascii=False)
    assert security_crypto.open_secret(data["ciphertext"]) == "sk-test-abcd1234"
