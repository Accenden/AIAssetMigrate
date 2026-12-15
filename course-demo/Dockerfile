FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends python3-venv \
    && rm -rf /var/lib/apt/lists/*
RUN python3 -m venv /opt/runner
ENV PATH="/opt/runner/bin:${PATH}"
WORKDIR /lesson
RUN python -m pip install --no-cache-dir "kuma-defuzex[otlp]==0.3.10"
COPY course-demo/evaluate.py course-demo/preflight.py course-demo/java_session.py ./
COPY course-demo/requirement.md course-demo/my-agent.jar /workspace/
COPY test-env/samples/clean/ /workspace/assets/
RUN mkdir /workspace/output
ENV AAM_MODEL_DIR=/model
ENV OTEL_TRACES_EXPORTER=otlp OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none
ENV PYTHONUNBUFFERED=1
CMD ["python", "evaluate.py"]
