FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    LA_DATA_ROOT=/data/life-assistant \
    LA_DEFAULT_TENANT=default \
    LA_MI_HEALTH_ENABLED=0

WORKDIR /opt/life-assistant

COPY requirements.txt /opt/life-assistant/requirements.txt
RUN pip install --no-cache-dir -r /opt/life-assistant/requirements.txt

COPY app /opt/life-assistant/app
COPY cli /opt/life-assistant/cli
COPY deploy /opt/life-assistant/deploy
COPY hermes /opt/life-assistant/hermes

RUN printf '#!/usr/bin/env bash\nexec python /opt/life-assistant/cli/la_cli.py "$@"\n' > /usr/local/bin/la-cli \
    && chmod +x /usr/local/bin/la-cli

EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/healthz', timeout=3)" || exit 1

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "1", "--no-access-log"]
