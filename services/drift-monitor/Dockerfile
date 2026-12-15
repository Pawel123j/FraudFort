# FraudFort model and drift monitor (PSI / KS / JS over fraud-score windows).
FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=/app UV_NATIVE_TLS=1 \
    UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy PATH=/app/.venv/bin:$PATH

COPY --from=ghcr.io/astral-sh/uv:0.9 /uv /usr/local/bin/uv
WORKDIR /app
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev
COPY monitor ./monitor

RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin monitor \
    && chown -R 10001:10001 /app
USER 10001:10001

EXPOSE 8001
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=5 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://localhost:8001/health').read()"
CMD ["python", "-m", "monitor.service"]
