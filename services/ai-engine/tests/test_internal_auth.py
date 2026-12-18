import time


def test_health_requires_hmac(client):
    response = client.get("/internal/v1/health")
    assert response.status_code == 401


def test_health_accepts_valid_signature(client, signed):
    headers = signed("GET", "/internal/v1/health")
    response = client.get("/internal/v1/health", headers=headers)
    assert response.status_code == 200
    assert response.json()["status"] == "ok"


def test_stale_timestamp_is_rejected(client, signed):
    stale = str(int(time.time() * 1000) - 120_000)
    headers = signed("GET", "/internal/v1/health", timestamp=stale)
    assert client.get("/internal/v1/health", headers=headers).status_code == 401


def test_tampered_signature_is_rejected(client, signed):
    headers = signed("GET", "/internal/v1/health")
    headers["X-Signature"] = "0" * 64
    assert client.get("/internal/v1/health", headers=headers).status_code == 401


def test_missing_headers_are_rejected(client):
    assert client.get("/internal/v1/health", headers={"X-Trace-Id": "abc"}).status_code == 401
