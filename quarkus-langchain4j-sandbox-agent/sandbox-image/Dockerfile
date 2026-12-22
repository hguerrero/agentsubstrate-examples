# Sandbox image for the Quarkus + LangChain4j agent: a stateful Python code-execution
# server (see server.py). It runs inside an Agent Substrate actor.
FROM python:3.13-slim

# A few libraries so the model's data-analysis code works without network access:
# Substrate actors have no egress until you attach an egress policy.
RUN pip install --no-cache-dir numpy pandas

# Run as a plain user. The server listens on 8080, so it needs no privileges.
RUN useradd --uid 10001 --user-group --no-create-home sandbox \
 && mkdir /workspace && chown 10001:10001 /workspace
COPY server.py /opt/sandbox/server.py

USER 10001:10001
WORKDIR /workspace
ENV PYTHONUNBUFFERED=1 PORT=8080 WORKSPACE=/workspace
EXPOSE 8080
ENTRYPOINT ["python3", "/opt/sandbox/server.py"]
