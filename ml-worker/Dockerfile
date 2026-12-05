FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY ml_worker ./ml_worker
COPY templates ./templates
ENV TEMPLATE_DIR=/app/templates
RUN useradd -r -u 10001 mlworker
USER mlworker
EXPOSE 8090
HEALTHCHECK CMD python -c "import urllib.request;urllib.request.urlopen('http://127.0.0.1:8090/healthz')" || exit 1
CMD ["python", "-m", "ml_worker.cli", "serve", "--host", "0.0.0.0", "--port", "8090"]
