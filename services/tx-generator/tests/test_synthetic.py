import json
import re

import pytest

from generator.cli import main
from generator.synthetic import POISON_MESSAGES, generate, golden_events

API_FIELDS = {"cardId", "customerId", "amount", "currency", "merchantCategory", "country", "occurredAt", "deviceId"}


def test_same_seed_same_events_different_seed_different_events():
    a = [e.to_message() for e in generate(7, 50)]
    assert a == [e.to_message() for e in generate(7, 50)]
    assert a != [e.to_message() for e in generate(8, 50)]


def test_event_ids_are_unique_across_profiles_and_seeds():
    ids = [e.event_id for seed in (1, 2) for prof in ("baseline", "shifted") for e in generate(seed, 200, prof)]
    ids += [g.event.event_id for g in golden_events()]
    assert len(ids) == len(set(ids))
    assert all(re.fullmatch(r"[A-Za-z0-9._:-]{1,64}", i) for i in ids)


@pytest.mark.parametrize("profile", ["baseline", "shifted"])
def test_events_match_the_orchestrator_contract_and_are_synthetic(profile):
    for e in generate(3, 300, profile):
        tx = e.transaction
        assert set(tx) <= API_FIELDS
        assert re.fullmatch(r"tok_syn_[0-9a-f]{12}", tx["cardId"]), tx["cardId"]  # a token, never a PAN
        assert not re.search(r"\d{13,19}", tx["cardId"])
        assert tx["customerId"].startswith("syn-cust-")
        assert tx.get("deviceId", "syn-dev-").startswith("syn-dev-")
        assert re.fullmatch(r"\d+\.\d{2}", tx["amount"]) and 0 < float(tx["amount"]) <= 25_000
        assert re.fullmatch(r"[A-Z]{3}", tx["currency"])
        assert re.fullmatch(r"[0-9]{4}", tx["merchantCategory"])
        assert re.fullmatch(r"[A-Z]{2}", tx["country"])
        assert tx["occurredAt"].endswith("Z")


def test_shifted_profile_moves_amounts_up():
    base = sorted(float(e.transaction["amount"]) for e in generate(1, 400, "baseline"))
    shifted = sorted(float(e.transaction["amount"]) for e in generate(1, 400, "shifted"))
    assert shifted[200] > 5 * base[200]


def test_golden_events_are_stable():
    golden = {g.event.event_id: g for g in golden_events()}
    assert set(golden) == {"golden-approve", "golden-review", "golden-block", "golden-amount"}
    assert golden["golden-block"].expected_decision == "BLOCKED"
    assert golden["golden-amount"].expected_decision_reasons == (
        "score_at_or_above_review_threshold", "amount_at_or_above_review_limit")


def test_unknown_profile_rejected():
    with pytest.raises(ValueError):
        list(generate(1, 1, "weekend"))


def test_poison_messages_are_invalid_for_the_contract():
    assert len(POISON_MESSAGES) == 3
    with pytest.raises(json.JSONDecodeError):
        json.loads(POISON_MESSAGES[0])
    assert "transaction" not in json.loads(POISON_MESSAGES[1])
    assert json.loads(POISON_MESSAGES[2])["transaction"]["amount"] < 0


def test_cli_dry_run_prints_json_lines(capsys):
    assert main(["--dry-run", "--count", "3", "--seed", "5"]) == 0
    lines = capsys.readouterr().out.strip().splitlines()
    assert len(lines) == 3
    assert json.loads(lines[0])["eventId"] == "gen-base-5-000000"
    assert main(["--dry-run", "--golden"]) == 0
    assert len(capsys.readouterr().out.strip().splitlines()) == 4
