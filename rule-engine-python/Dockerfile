FROM ghcr.io/astral-sh/uv:0.13.5@sha256:32a7bb39b496babbd997b0a39a4d66c126bdaf5661b302bf6f06abda8deca6ff AS uv
FROM eclipse-temurin:17-jre-jammy@sha256:b3054a20e1a851574cdb1692dd0db5310c647e62214a2a7abecbec1b9e3ae8f1
COPY --from=uv /uv /usr/local/bin/uv
ENV UV_PYTHON_INSTALL_DIR=/opt/managed-python UV_PROJECT_ENVIRONMENT=/opt/supervisor \
    UV_LINK_MODE=copy PYTHON_MANAGED_VERSION=3.12.12 PYTHON_BASE_PROFILE=temurin17-jammy-cpu-v1 \
    PYTHON_BASE_IMAGE_DIGEST=sha256:b3054a20e1a851574cdb1692dd0db5310c647e62214a2a7abecbec1b9e3ae8f1 \
    PYTHON_STATE_DIR=/state PYTHON_NODE_DIR=/node PYTHON_EXCHANGE_DIR=/exchange \
    PYTHON_LISTEN=0.0.0.0:50051 PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 HOME=/tmp/home
WORKDIR /opt/tianshu/runtime
COPY pyproject.toml uv.lock ./
RUN uv python install "$PYTHON_MANAGED_VERSION" && \
    uv sync --locked --no-dev --managed-python --python "$PYTHON_MANAGED_VERSION" --no-build && \
    uv cache clean && chmod -R a+rX /opt/managed-python /opt/supervisor && \
    mkdir -p /state /node /exchange/incoming /exchange/exports && \
    chown -R 65532:65532 /state /node /exchange
COPY tianshu_runtime ./tianshu_runtime
COPY tianshu ./tianshu
ENV UV_CACHE_DIR=/node/uv-cache
USER 65532:65532
ENTRYPOINT ["/opt/supervisor/bin/python", "-m", "tianshu_runtime.server"]
