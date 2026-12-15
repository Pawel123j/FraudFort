"""Builds a model-and-drift report from score windows. No I/O: fed by monitor.store."""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field
from typing import Sequence

from monitor.metrics import js_divergence, ks_2samp, psi

MODEL_KIND = "rule-based heuristic (not a trained ML model)"


@dataclass(frozen=True)
class Thresholds:
    psi: float = 0.2
    ks_statistic: float = 0.15
    js_divergence: float = 0.1
    min_window: int = 50

    def as_dict(self) -> dict[str, float]:
        return {"psi": self.psi, "ks_statistic": self.ks_statistic, "js_divergence": self.js_divergence}


@dataclass(frozen=True)
class Window:
    """Transactions of one window, newest last. `scores` holds only SCORED rows."""

    scores: Sequence[float]
    decisions: Sequence[str | None] = ()
    scoring_statuses: Sequence[str | None] = ()
    model_versions: Sequence[str | None] = ()
    first_created_at: str | None = None
    last_created_at: str | None = None


@dataclass(frozen=True)
class Reviews:
    reviewed_alerts: int = 0
    confirmed_fraud: int = 0


@dataclass
class Report:
    status: str
    reference_size: int
    current_size: int
    psi: float | None
    ks_statistic: float | None
    js_divergence: float | None
    details: dict = field(default_factory=dict)


def _health(current: Window, reviews: Reviews) -> dict:
    statuses = [s for s in current.scoring_statuses if s is not None]
    decisions = Counter(d for d in current.decisions if d is not None)
    return {
        "window_size": len(current.decisions) or len(current.scores),
        "decision_mix": {k: decisions.get(k, 0) for k in ("APPROVED", "REVIEW", "BLOCKED")},
        "mean_score": round(sum(current.scores) / len(current.scores), 6) if current.scores else None,
        "scoring_unavailable_rate": round(statuses.count("UNAVAILABLE") / len(statuses), 6) if statuses else None,
        "model_versions": dict(sorted(Counter(v for v in current.model_versions if v).items())),
        "reviewed_alerts": reviews.reviewed_alerts,
        "confirmed_fraud": reviews.confirmed_fraud,
        "alert_precision": round(reviews.confirmed_fraud / reviews.reviewed_alerts, 6)
        if reviews.reviewed_alerts else None,
    }


def build_report(reference: Window, current: Window, reviews: Reviews,
                 thresholds: Thresholds = Thresholds()) -> Report:
    details: dict = {
        "model_kind": MODEL_KIND,
        "score_field": "fraud_score of SCORED transactions",
        "thresholds": thresholds.as_dict(),
        "min_window": thresholds.min_window,
        "reference": {"size": len(reference.scores), "from": reference.first_created_at,
                      "to": reference.last_created_at},
        "current": {"size": len(current.scores), "from": current.first_created_at,
                    "to": current.last_created_at},
        "model_health": _health(current, reviews),
    }
    if len(reference.scores) < thresholds.min_window or len(current.scores) < thresholds.min_window:
        details.update(metrics={}, breaches=[])
        return Report("INSUFFICIENT_DATA", len(reference.scores), len(current.scores), None, None, None, details)

    p = psi(reference.scores, current.scores)
    d, p_value = ks_2samp(reference.scores, current.scores)
    js = js_divergence(reference.scores, current.scores)
    metrics = {"psi": round(p, 6), "ks_statistic": round(d, 6), "ks_p_value": round(p_value, 6),
               "js_divergence": round(js, 6)}
    breaches = [k for k, limit in thresholds.as_dict().items() if metrics[k] >= limit]
    details.update(metrics=metrics, breaches=breaches)
    return Report("DRIFT" if breaches else "OK", len(reference.scores), len(current.scores),
                  metrics["psi"], metrics["ks_statistic"], metrics["js_divergence"], details)
