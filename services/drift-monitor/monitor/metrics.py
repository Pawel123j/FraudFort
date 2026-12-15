"""Distribution-shift statistics for fraud scores in [0, 1]. Pure Python, no numpy.

PSI and Jensen-Shannon use the same fixed bins over [0, 1] (scores are bounded, so fixed bins are
comparable across reports). KS works on the raw samples.
"""

from __future__ import annotations

import math
from bisect import bisect_right
from typing import Sequence

DEFAULT_BINS = 10
# Additive (Laplace) smoothing for PSI: half a count per bin. Keeps PSI finite for empty bins and
# stops a few hundred samples of a discrete score from reading as drift between two draws of the
# same traffic (a hard 1e-4 floor did: PSI 0.1-0.2 between two baseline samples).
SMOOTHING = 0.5


def histogram(values: Sequence[float], bins: int = DEFAULT_BINS, smoothing: float = 0.0) -> list[float]:
    """Share of values in each of `bins` equal-width bins over [0, 1]; 1.0 falls in the last bin.

    `smoothing` adds that many pseudo-counts to every bin before normalising.
    """
    if bins < 1:
        raise ValueError("bins must be >= 1")
    if not values:
        raise ValueError("histogram of an empty sample")
    counts = [0] * bins
    for v in values:
        if not 0.0 <= v <= 1.0 or math.isnan(v):
            raise ValueError(f"score outside [0, 1]: {v}")
        counts[min(int(v * bins), bins - 1)] += 1
    total = len(values) + smoothing * bins
    return [(c + smoothing) / total for c in counts]


def psi(reference: Sequence[float], current: Sequence[float], bins: int = DEFAULT_BINS) -> float:
    """Population stability index: sum((cur - ref) * ln(cur / ref)) over bins. 0 = identical.

    Rule of thumb: < 0.1 stable, 0.1-0.2 moderate shift, >= 0.2 significant shift.
    """
    ref = histogram(reference, bins, SMOOTHING)
    cur = histogram(current, bins, SMOOTHING)
    return sum((c - r) * math.log(c / r) for r, c in zip(ref, cur))


def js_divergence(reference: Sequence[float], current: Sequence[float], bins: int = DEFAULT_BINS) -> float:
    """Jensen-Shannon divergence in bits (base 2): symmetric, 0 = identical, 1 = disjoint."""
    p = histogram(reference, bins)
    q = histogram(current, bins)
    m = [(a + b) / 2 for a, b in zip(p, q)]

    def kl(x: list[float], y: list[float]) -> float:
        return sum(a * math.log2(a / b) for a, b in zip(x, y) if a > 0)

    return 0.5 * kl(p, m) + 0.5 * kl(q, m)


def ks_2samp(reference: Sequence[float], current: Sequence[float]) -> tuple[float, float]:
    """Two-sample Kolmogorov-Smirnov: (D statistic, asymptotic two-sided p-value).

    D is the largest gap between the two empirical CDFs, evaluated at every observed value, so
    ties (scores are discrete) are handled correctly. The p-value uses the Kolmogorov
    distribution with the Stephens small-sample correction; it is approximate for heavily tied
    data and is reported, not used for the alert decision.
    """
    if not reference or not current:
        raise ValueError("KS of an empty sample")
    a = sorted(reference)
    b = sorted(current)
    n, m = len(a), len(b)
    d = 0.0
    for x in sorted(set(a) | set(b)):
        d = max(d, abs(bisect_right(a, x) / n - bisect_right(b, x) / m))
    en = math.sqrt(n * m / (n + m))
    return d, _kolmogorov_sf((en + 0.12 + 0.11 / en) * d)


def _kolmogorov_sf(lam: float) -> float:
    if lam <= 0:
        return 1.0
    total = 0.0
    for j in range(1, 101):
        term = 2 * (-1) ** (j - 1) * math.exp(-2 * j * j * lam * lam)
        total += term
        if abs(term) < 1e-12:
            break
    return min(1.0, max(0.0, total))
