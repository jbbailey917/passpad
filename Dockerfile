FROM python:3.13-alpine
COPY passpad.py /app/passpad.py
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
USER 1000:1000
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s CMD ["python3", "/app/passpad.py", "--check"]
ENTRYPOINT ["python3", "/app/passpad.py", "--data", "/data"]
