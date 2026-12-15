from monitor.report import MODEL_KIND, Reviews, Thresholds, Window, build_report


def _window(scores, decisions=None, statuses=None):
    n = len(scores)
    return Window(scores=scores, decisions=decisions or ["APPROVED"] * n,
                  scoring_statuses=statuses or ["SCORED"] * n, model_versions=["heuristic-0.1.0"] * n,
                  first_created_at="2026-06-01T00:00:00+00:00", last_created_at="2026-06-02T00:00:00+00:00")


def test_insufficient_data_below_min_window():
    report = build_report(_window([0.0] * 49), _window([0.0] * 100), Reviews(), Thresholds(min_window=50))
    assert report.status == "INSUFFICIENT_DATA"
    assert report.psi is None and report.ks_statistic is None and report.js_divergence is None
    assert report.details["breaches"] == []
    assert report.details["model_kind"] == MODEL_KIND


def test_ok_when_distributions_match():
    base = [0.0] * 90 + [0.2] * 10
    report = build_report(_window(base), _window([0.0] * 88 + [0.2] * 12), Reviews())
    assert report.status == "OK"
    assert report.details["breaches"] == []
    assert report.psi < 0.2


def test_drift_lists_every_breached_metric():
    ref = [0.0] * 95 + [0.2] * 5
    cur = [0.0] * 40 + [0.4] * 40 + [0.7] * 20
    report = build_report(_window(ref), _window(cur, decisions=["APPROVED"] * 40 + ["REVIEW"] * 40 + ["BLOCKED"] * 20),
                          Reviews(reviewed_alerts=4, confirmed_fraud=3))
    assert report.status == "DRIFT"
    assert set(report.details["breaches"]) == {"psi", "ks_statistic", "js_divergence"}
    health = report.details["model_health"]
    assert health["decision_mix"] == {"APPROVED": 40, "REVIEW": 40, "BLOCKED": 20}
    assert health["alert_precision"] == 0.75
    assert health["model_versions"] == {"heuristic-0.1.0": 100}


def test_unavailable_rate_and_mean_score_use_current_window():
    cur = _window([0.2] * 60, statuses=["SCORED"] * 60 + ["UNAVAILABLE"] * 15,
                  decisions=["APPROVED"] * 60 + ["REVIEW"] * 15)
    report = build_report(_window([0.2] * 60), cur, Reviews())
    health = report.details["model_health"]
    assert health["scoring_unavailable_rate"] == 0.2
    assert health["mean_score"] == 0.2
    assert health["alert_precision"] is None
