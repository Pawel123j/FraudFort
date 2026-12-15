# FraudFort synthetic transaction generator (publishes to Kafka). Same base as the scoring service.
FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=/app UV_NATIVE_TLS=1 \
    UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy PATH=/app/.venv/bin:$PATH

COPY --from=ghcr.io/astral-sh/uv:0.9 /uv /usr/local/bin/uv
WORKDIR /app
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev
COPY generator ./generator

RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin generator \
    && chown -R 10001:10001 /app
USER 10001:10001

ENTRYPOINT ["python", "-m", "generator.cli"]
CMD ["--help"]
