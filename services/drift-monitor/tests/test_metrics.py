import math
import random

import pytest

from monitor.metrics import histogram, js_divergence, ks_2samp, psi


def test_histogram_puts_one_in_last_bin_and_sums_to_one():
    h = histogram([0.0, 0.05, 0.5, 1.0], bins=10)
    assert h[0] == pytest.approx(0.5)
    assert h[5] == pytest.approx(0.25)
    assert h[9] == pytest.approx(0.25)
    assert sum(histogram([0.1, 0.2], bins=10, smoothing=0.5)) == pytest.approx(1.0)


@pytest.mark.parametrize("bad", [[-0.1], [1.01], [math.nan]])
def test_histogram_rejects_scores_outside_unit_interval(bad):
    with pytest.raises(ValueError):
        histogram(bad)


def test_histogram_rejects_empty_sample():
    with pytest.raises(ValueError):
        histogram([])


def test_identical_samples_have_no_drift():
    sample = [i / 100 for i in range(100)]
    assert psi(sample, sample) == pytest.approx(0.0)
    assert js_divergence(sample, sample) == pytest.approx(0.0)
    d, p = ks_2samp(sample, sample)
    assert d == 0.0
    assert p == 1.0


def test_psi_matches_hand_computed_value():
    # Two bins: reference 50/50, current 80/20, 100 samples each, smoothing 0.5 per bin.
    ref = [0.1] * 50 + [0.9] * 50
    cur = [0.1] * 80 + [0.9] * 20
    r = [50.5 / 101, 50.5 / 101]
    c = [80.5 / 101, 20.5 / 101]
    expected = sum((ci - ri) * math.log(ci / ri) for ri, ci in zip(r, c))
    assert psi(ref, cur, bins=2) == pytest.approx(expected)
    assert psi(ref, cur, bins=2) == pytest.approx(0.4063, abs=1e-3)


def test_psi_is_finite_when_a_bin_is_empty():
    assert math.isfinite(psi([0.0] * 100, [1.0] * 100))


def test_js_is_one_bit_for_disjoint_and_symmetric():
    a = [0.05] * 10
    b = [0.95] * 10
    assert js_divergence(a, b) == pytest.approx(1.0)
    rng = random.Random(1)
    x = [rng.random() for _ in range(200)]
    y = [rng.random() ** 2 for _ in range(200)]
    assert js_divergence(x, y) == pytest.approx(js_divergence(y, x))


def test_ks_statistic_handles_ties_and_detects_shift():
    d, p = ks_2samp([0.0] * 90 + [0.2] * 10, [0.0] * 50 + [0.2] * 50)
    assert d == pytest.approx(0.4)
    assert p < 1e-5
    d_same, p_same = ks_2samp([0.0] * 90 + [0.2] * 10, [0.0] * 88 + [0.2] * 12)
    assert d_same == pytest.approx(0.02)
    assert p_same > 0.5


def test_ks_rejects_empty():
    with pytest.raises(ValueError):
        ks_2samp([], [0.1])
