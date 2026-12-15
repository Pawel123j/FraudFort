"""Publish synthetic transactions to Kafka (or print them with --dry-run).

    python -m generator.cli --bootstrap localhost:9092 --seed 1 --count 200 --profile baseline
    python -m generator.cli --golden            # the four golden events
    python -m generator.cli --poison            # invalid messages for the dead-letter path
    python -m generator.cli --dry-run --count 3 # JSON lines on stdout, no broker needed
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from typing import Iterable

from generator.synthetic import POISON_MESSAGES, PROFILES, Event, generate, golden_events


def _messages(args: argparse.Namespace) -> Iterable[tuple[bytes | None, bytes]]:
    if args.poison:
        for raw in POISON_MESSAGES:
            yield None, raw
        return
    events: Iterable[Event] = (g.event for g in golden_events()) if args.golden \
        else generate(args.seed, args.count, args.profile)
    for event in events:
        # Key by card: events of one card stay ordered on one partition.
        yield event.transaction["cardId"].encode(), json.dumps(event.to_message(), separators=(",", ":")).encode()


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--bootstrap", default=os.environ.get("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092"))
    p.add_argument("--topic", default=os.environ.get("FRAUDFORT_KAFKA_TOPIC", "fraudfort.transactions.v1"))
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--count", type=int, default=100)
    p.add_argument("--profile", choices=PROFILES, default="baseline")
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--golden", action="store_true", help="publish the fixed golden events")
    mode.add_argument("--poison", action="store_true", help="publish invalid messages (DLT demo)")
    p.add_argument("--dry-run", action="store_true", help="print JSON lines instead of publishing")
    args = p.parse_args(argv)

    if args.dry_run:
        for _, value in _messages(args):
            sys.stdout.write(value.decode() + "\n")
        return 0

    from confluent_kafka import Producer  # imported lazily: --dry-run and tests need no broker

    producer = Producer({"bootstrap.servers": args.bootstrap, "enable.idempotence": True,
                         "acks": "all", "client.id": "fraudfort-tx-generator"})
    failures: list[str] = []

    def on_delivery(err, msg):  # noqa: ANN001 - confluent callback signature
        if err is not None:
            failures.append(str(err))

    sent = 0
    for key, value in _messages(args):
        producer.produce(args.topic, key=key, value=value, on_delivery=on_delivery)
        producer.poll(0)
        sent += 1
    remaining = producer.flush(30)
    if remaining or failures:
        print(f"failed: {len(failures)} errors, {remaining} undelivered", file=sys.stderr)
        return 1
    print(f"published {sent} message(s) to {args.topic}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
