FROM python:3.13-slim

WORKDIR /app

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PORT=8000

RUN apt-get update && apt-get install -y --no-install-recommends \
    curl \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY . .

RUN useradd -r -u 10001 app && mkdir -p /app/data && chown -R app /app
USER app

EXPOSE 8000

CMD ["sh", "-c", "uvicorn core.server:app --host 0.0.0.0 --port ${PORT:-8000}"]
