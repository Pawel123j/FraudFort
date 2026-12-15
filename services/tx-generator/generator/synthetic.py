"""Deterministic synthetic transactions. No real card numbers, people or merchants.

Every identifier is generated: cards are ``tok_syn_<hex>`` tokens (never a PAN), customers
``syn-cust-NNNN``, devices ``syn-dev-NNNN``. The same ``seed`` and ``profile`` always produce the
same events, so a test can assert on the outcome.

Profiles:
    baseline  everyday traffic: small amounts, daytime, common merchant categories, a little noise
    shifted   the same customers after a distribution shift: larger amounts, more night-time and
              high-risk merchant categories. Used to show the drift monitor reacting.

``golden_events()`` is a short fixed list with the decision each one must get from the default
policy (see services/orchestrator DecisionEngine and services/scoring HeuristicModel).
"""

from __future__ import annotations

import random
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Iterator

PROFILES = ("baseline", "shifted")

_BASE_TIME = datetime(2026, 6, 1, tzinfo=timezone.utc)
_COMMON_MCC = ["5411", "5812", "5999", "4111", "5732", "5541", "5912"]
_RISKY_MCC = ["7995", "6011", "4829", "6051"]
_COUNTRIES = ["PL", "PL", "PL", "DE", "CZ", "FR", "NL"]
_RISKY_COUNTRIES = ["NG", "VE"]


@dataclass(frozen=True)
class Event:
    event_id: str
    transaction: dict

    def to_message(self) -> dict:
        return {"eventId": self.event_id, "transaction": self.transaction}


def _tx(card: str, customer: str, amount: str, mcc: str, country: str, device: str | None,
        occurred_at: datetime, currency: str = "EUR") -> dict:
    tx = {
        "cardId": card,
        "customerId": customer,
        "amount": amount,
        "currency": currency,
        "merchantCategory": mcc,
        "country": country,
        "occurredAt": occurred_at.isoformat().replace("+00:00", "Z"),
    }
    if device is not None:
        tx["deviceId"] = device
    return tx


def _card(rng: random.Random, customer_no: int) -> str:
    # Stable per customer within a run, never a card number.
    return f"tok_syn_{customer_no:04d}{rng.getrandbits(32):08x}"[:24]


def generate(seed: int, count: int, profile: str = "baseline") -> Iterator[Event]:
    if profile not in PROFILES:
        raise ValueError(f"unknown profile {profile!r}, expected one of {PROFILES}")
    if count < 0:
        raise ValueError("count must be >= 0")
    rng = random.Random(f"{profile}:{seed}")
    shifted = profile == "shifted"
    cards: dict[int, str] = {}
    for i in range(count):
        customer_no = rng.randrange(1, 300)
        card = cards.setdefault(customer_no, _card(rng, customer_no))

        # Amount: log-normal around ~45 EUR; the shifted profile moves the bulk upwards.
        amount = rng.lognormvariate(3.8 if not shifted else 6.6, 0.9 if not shifted else 1.0)
        amount = max(0.5, min(amount, 25_000.0))

        hour = rng.choice(range(6, 23)) if rng.random() > (0.08 if not shifted else 0.45) else rng.choice(range(0, 6))
        occurred = _BASE_TIME + timedelta(days=i // 50, hours=hour, minutes=rng.randrange(60),
                                          seconds=rng.randrange(60))

        mcc = rng.choice(_RISKY_MCC) if rng.random() < (0.05 if not shifted else 0.35) else rng.choice(_COMMON_MCC)
        country = rng.choice(_RISKY_COUNTRIES) if rng.random() < (0.02 if not shifted else 0.10) else rng.choice(_COUNTRIES)
        device = None if rng.random() < (0.03 if not shifted else 0.15) else f"syn-dev-{customer_no:04d}"

        yield Event(
            event_id=f"gen-{profile[:4]}-{seed}-{i:06d}",
            transaction=_tx(card, f"syn-cust-{customer_no:04d}", f"{amount:.2f}", mcc, country, device, occurred),
        )


@dataclass(frozen=True)
class Golden:
    event: Event
    expected_decision: str
    expected_score: float
    expected_decision_reasons: tuple[str, ...]
    expected_score_reasons: tuple[str, ...]


def golden_events() -> list[Golden]:
    """Fixed events with the outcome the default stack must produce (asserted by the E2E test)."""
    day = datetime(2026, 6, 10, 14, 0, tzinfo=timezone.utc)
    night = datetime(2026, 6, 10, 3, 0, tzinfo=timezone.utc)
    return [
        Golden(Event("golden-approve", _tx("tok_syn_golden_a", "syn-cust-g001", "45.00", "5411", "PL",
                                           "syn-dev-g001", day)),
               "APPROVED", 0.0, ("score_below_review_threshold",), ()),
        Golden(Event("golden-review", _tx("tok_syn_golden_b", "syn-cust-g002", "1500.00", "5411", "PL",
                                          "syn-dev-g002", night)),
               "REVIEW", 0.4, ("score_at_or_above_review_threshold",), ("elevated_amount", "off_hours_utc")),
        Golden(Event("golden-block", _tx("tok_syn_golden_c", "syn-cust-g003", "7500.00", "7995", "PL",
                                         "syn-dev-g003", day)),
               "BLOCKED", 0.7, ("score_at_or_above_block_threshold",), ("high_amount", "high_risk_mcc:gambling")),
        Golden(Event("golden-amount", _tx("tok_syn_golden_d", "syn-cust-g004", "12000.00", "5411", "PL",
                                          "syn-dev-g004", day)),
               "REVIEW", 0.4, ("score_at_or_above_review_threshold", "amount_at_or_above_review_limit"),
               ("high_amount",)),
    ]


POISON_MESSAGES = (
    b"not json at all",
    b'{"eventId": "poison-missing-transaction"}',
    b'{"eventId": "poison-bad-amount", "transaction": {"cardId": "tok_syn_x", "customerId": "syn-cust-x",'
    b' "amount": -5, "currency": "EUR", "merchantCategory": "5411", "country": "PL",'
    b' "occurredAt": "2026-06-10T12:00:00Z"}}',
)
"""Invalid messages the orchestrator must route to the dead-letter topic without storing anything."""
