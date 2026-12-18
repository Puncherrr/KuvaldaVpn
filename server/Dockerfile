FROM python:3.12-slim

WORKDIR /app
COPY app.py .

RUN pip install --no-cache-dir cryptography

USER root
EXPOSE 8080
CMD ["python", "app.py"]
