from monitor.service import prometheus_text


def test_metrics_before_first_report():
    assert "fraudfort_drift_report_available 0" in prometheus_text(None)


def test_metrics_expose_status_and_values():
    text = prometheus_text({"status": "DRIFT", "psi": 1.5, "ks_statistic": 0.6, "js_divergence": 0.3,
                            "details": {"model_health": {"decision_mix": {"APPROVED": 3, "REVIEW": 2, "BLOCKED": 1}}}})
    assert "fraudfort_drift_psi 1.5" in text
    assert 'fraudfort_drift_status{status="DRIFT"} 1' in text
    assert 'fraudfort_drift_status{status="OK"} 0' in text
    assert 'fraudfort_window_decisions{decision="BLOCKED"} 1' in text
