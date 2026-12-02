from __future__ import annotations

import json

import pytest
from fastapi.testclient import TestClient


def test_low_risk_transaction_scores_zero(client: TestClient, low_risk_payload: dict) -> None:
    response = client.post("/score", json=low_risk_payload)

    assert response.status_code == 200
    body = response.json()
    assert body["fraud_score"] == 0.0
    assert body["reasons"] == []
    assert body["model_version"] == "heuristic-0.1.0"
    assert "scored_at" in body


def test_high_risk_transaction_scores_high_with_reasons(
    client: TestClient, high_risk_payload: dict
) -> None:
    response = client.post("/score", json=high_risk_payload)

    assert response.status_code == 200
    body = response.json()
    # 0.40 (high_amount) + 0.20 (off_hours) + 0.30 (gambling) + 0.15 (no device)
    # = 1.05, clamped to 1.0
    assert body["fraud_score"] == 1.0
    assert set(body["reasons"]) >= {
        "high_amount",
        "off_hours_utc",
        "high_risk_mcc:gambling",
        "missing_device",
    }


def test_elevated_amount_only_scores_partial(client: TestClient, low_risk_payload: dict) -> None:
    payload = {**low_risk_payload, "amount": 1500.0}

    body = client.post("/score", json=payload).json()

    assert body["fraud_score"] == 0.2
    assert body["reasons"] == ["elevated_amount"]


def test_high_risk_country_adds_risk(client: TestClient, low_risk_payload: dict) -> None:
    payload = {**low_risk_payload, "country": "RU"}

    body = client.post("/score", json=payload).json()

    assert body["fraud_score"] == 0.25
    assert body["reasons"] == ["high_risk_country"]


def test_invalid_currency_is_rejected(client: TestClient, low_risk_payload: dict) -> None:
    payload = {**low_risk_payload, "currency": "eur"}  # must be 3 uppercase letters

    assert client.post("/score", json=payload).status_code == 422


def test_unknown_field_is_rejected(client: TestClient, low_risk_payload: dict) -> None:
    payload = {**low_risk_payload, "ssn": "123-45-6789"}  # extra='forbid'

    assert client.post("/score", json=payload).status_code == 422


# --- Amount unit: major units of `currency`, as serialized by the orchestrator ---
# The orchestrator sends its validated BigDecimal unchanged (BigDecimal#toString),
# so the wire form can carry trailing zeros or an exponent. All of these must be
# read as major units: 1000 EUR crosses the `elevated_amount` threshold, while
# 1000 cents (= 10.00 EUR) would not.


@pytest.mark.parametrize(
    ("raw_amount", "expected_score", "expected_reasons"),
    [
        ("999.9999", 0.0, []),  # just below the threshold, max scale the API allows
        ("1000.0000", 0.2, ["elevated_amount"]),  # threshold, as BigDecimal(scale 4)
        ("1E+3", 0.2, ["elevated_amount"]),  # threshold, as BigDecimal(scale -3)
        ("4999.9999", 0.2, ["elevated_amount"]),
        ("5000.00", 0.4, ["high_amount"]),
    ],
)
def test_amount_is_read_in_major_units_as_sent_by_orchestrator(
    client: TestClient,
    low_risk_payload: dict,
    raw_amount: str,
    expected_score: float,
    expected_reasons: list[str],
) -> None:
    # Build the body by hand so the number keeps the orchestrator's exact JSON form.
    body = json.dumps({**low_risk_payload, "amount": 0}).replace(
        '"amount": 0', f'"amount": {raw_amount}'
    )
    assert f'"amount": {raw_amount}' in body

    response = client.post(
        "/score", content=body, headers={"Content-Type": "application/json"}
    )

    assert response.status_code == 200
    assert response.json()["fraud_score"] == expected_score
    assert response.json()["reasons"] == expected_reasons


def test_response_contract_requires_score_version_and_timestamp(client: TestClient) -> None:
    # The orchestrator treats a body without `fraud_score` as UNAVAILABLE and
    # `reasons` as optional; this pins the Python side of that agreement.
    schema = client.get("/openapi.json").json()["components"]["schemas"]["ScoreResponse"]

    assert set(schema["required"]) == {"fraud_score", "model_version", "scored_at"}
    assert "reasons" in schema["properties"]
