ARG NODE_BUILD_IMAGE=node:26-bookworm
ARG JAVA_IMAGE=eclipse-temurin:17-jre-jammy
FROM ${NODE_BUILD_IMAGE} AS dependencies
WORKDIR /opt/tianshu/rule-engine-ai
COPY docker/ai-runtime/package*.json offline/
# 市场与天枢插件共享根目录锁定的 DSH peer 依赖，避免载入第二份 Harness。
RUN --mount=type=cache,target=/root/.npm \
    npm ci --prefix offline --legacy-peer-deps --ignore-scripts --no-fund --no-audit \
    && test -x offline/node_modules/.bin/node
ENV PATH="/opt/tianshu/rule-engine-ai/offline/node_modules/.bin:${PATH}"
COPY rule-engine-ai/package*.json ./
COPY rule-engine-ai/packages/ packages/
RUN --mount=type=cache,target=/root/.npm \
    npm ci --omit=dev --prefer-offline --ignore-scripts --no-fund --no-audit
COPY rule-engine-ai/src/ src/
COPY rule-engine-ai/plugins/ plugins/
COPY docker/ai-runtime/profile.mjs offline/
COPY --chmod=755 docker/ai-runtime/node.sh offline/

FROM ${JAVA_IMAGE}
WORKDIR /opt/tianshu/rule-engine-ai
COPY --from=dependencies /opt/tianshu/rule-engine-ai/ ./
ENV PATH="/opt/tianshu/rule-engine-ai/offline/node_modules/.bin:${PATH}"
RUN --network=none java -version && command -v wget && node --version && pnpm --version \
    && node src/officePreviewRuntime.mjs && node packages/tianshu-sftp-filesystem/shell.mjs
RUN --network=none \
    --mount=type=bind,source=docker/ai.config.example.json,target=/opt/tianshu/ai.json \
    --mount=type=bind,source=docker/ai-runtime/test.mjs,target=/opt/tianshu/rule-engine-ai/offline/test.mjs \
    node offline/test.mjs
WORKDIR /app
