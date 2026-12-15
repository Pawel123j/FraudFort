# Synthetic transaction generator

Publishes deterministic, synthetic transactions to the Kafka topic `fraudfort.transactions.v1`.
No real data: cards are generated tokens (`tok_syn_*`, never a card number), customers
`syn-cust-*`, devices `syn-dev-*`.

```bash
uv sync --frozen
uv run --frozen python -m generator.cli --dry-run --count 3          # print, no broker
uv run --frozen python -m generator.cli --bootstrap 127.0.0.1:9094 --seed 1 --count 200
uv run --frozen python -m generator.cli --bootstrap 127.0.0.1:9094 --golden
uv run --frozen python -m generator.cli --bootstrap 127.0.0.1:9094 --seed 3 --count 200 --profile shifted
uv run --frozen python -m generator.cli --bootstrap 127.0.0.1:9094 --poison   # dead-letter demo
uv run --frozen python -m pytest
```

Message: `{"eventId": "gen-base-1-000000", "transaction": {cardId, customerId, amount, currency,
merchantCategory, country, deviceId?, occurredAt}}`, keyed by `cardId`. Same seed and profile, same
events. `baseline` is everyday traffic; `shifted` moves amounts up and adds night-time and
high-risk merchant categories, to show the drift monitor reacting. `--golden` sends four fixed
events whose expected decision is listed in `docs/e2e.md`.
