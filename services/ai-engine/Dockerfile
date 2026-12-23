# syntax=docker/dockerfile:1

FROM python:3.12-slim AS builder
WORKDIR /build

RUN python -m venv /opt/venv
ENV PATH="/opt/venv/bin:$PATH"

COPY requirements.txt ./
RUN grep -vE '^pytest' requirements.txt > /tmp/runtime-requirements.txt \
    && pip install --no-cache-dir --upgrade pip \
    && pip install --no-cache-dir -r /tmp/runtime-requirements.txt

FROM python:3.12-slim AS runtime
ENV TZ=Asia/Shanghai \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONPATH=/app \
    PATH="/opt/venv/bin:$PATH"

RUN addgroup --system appgroup && adduser --system --ingroup appgroup appuser
WORKDIR /app

COPY --from=builder /opt/venv /opt/venv
COPY main.py ./
COPY core ./core
COPY agent ./agent
COPY evidence ./evidence
COPY mcp ./mcp
COPY providers ./providers
COPY rag ./rag
COPY valuation ./valuation
COPY eval ./eval

RUN chown -R appuser:appgroup /app
USER appuser
EXPOSE 8091

HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=5 \
  CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8091/metrics', timeout=3)" || exit 1

CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8091"]
