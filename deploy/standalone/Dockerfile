# Multi-target production Dockerfile (JDK 25 + glibc epoll + pre-trained Leyden AOT):
#   --target app       (default) All-in-one standalone image (Gateway + embedded Protocol/Control + UI + Nginx)
#   --target gateway   3-process Gateway + Portal/Console UI + Nginx
#   --target protocol  3-process Protocol upstream adapter
#   --target control   3-process Control ledger, catalog & scheduler
# Pass --build-arg ENABLE_AOT=false for faster local dev builds without AOT training.

FROM --platform=$BUILDPLATFORM maven:3.9.11-eclipse-temurin-21 AS backend
WORKDIR /src
COPY .mvn/ .mvn/
COPY pom.xml ./
COPY common/ common/
COPY control/ control/
COPY protocol/ protocol/
COPY gateway/ gateway/
# The architecture check runs in the full checkout and CI; this build context omits its Python sources.
RUN --mount=type=cache,id=zooway-maven,target=/root/.m2,sharing=locked \
    mvn -B -ntp -Denforcer.skip=true -Dmaven.test.skip=true -Dkotlin.compiler.daemon=false clean package

FROM --platform=$BUILDPLATFORM node:22-alpine AS sites
WORKDIR /src
COPY portal-fe/package*.json portal-fe/
COPY control-fe/package*.json control-fe/
RUN --mount=type=cache,target=/root/.npm \
    npm --prefix portal-fe ci --no-audit && npm --prefix control-fe ci --no-audit
COPY common-fe/ common-fe/
COPY portal-fe/ portal-fe/
COPY control-fe/ control-fe/
RUN npm --prefix portal-fe run build -- --base=/portal/ && \
    npm --prefix control-fe run build -- --base=/control/ && \
    chmod -R a+rX portal-fe/dist control-fe/dist

# Shared Azul Zulu JDK 25 official runtime base (same Azul Zulu 25 + glibc family as our capacity benchmarks).
FROM azul-zulu:25-jre-headless AS runtime-base
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates curl tzdata && \
    rm -rf /var/lib/apt/lists/* && \
    groupadd -g 10001 zooway && \
    useradd -u 10001 -g 10001 -d /opt/zooway -s /usr/sbin/nologin zooway && \
    mkdir -p /opt/zooway /var/lib/zooway/logs && \
    chown -R 10001:10001 /opt/zooway /var/lib/zooway/logs

# Extract Spring Boot JARs into Leyden AOT-compatible flat layouts at canonical paths.
FROM runtime-base AS extracted
COPY --from=backend /src/gateway/target/gateway-*.jar /tmp/jars/gateway.jar
COPY --from=backend /src/protocol/target/protocol-*.jar /tmp/jars/protocol.jar
COPY --from=backend /src/control/target/control-*.jar /tmp/jars/control.jar
RUN set -eu; \
    for role in gateway protocol control; do \
      java -Djarmode=tools -jar "/tmp/jars/${role}.jar" extract --destination "/opt/zooway/${role}"; \
      mv "/opt/zooway/${role}/${role}.jar" "/opt/zooway/${role}/application.jar"; \
      test -s "/opt/zooway/${role}/application.jar"; \
    done; \
    rm -rf /tmp/jars

# Intermediate AOT training base (PostgreSQL is never copied into any final runtime image).
FROM runtime-base AS aot-base
RUN apt-get update && \
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      -o Acquire::Retries=5 -o Acquire::http::Timeout=60 postgresql && \
    rm -rf /var/lib/apt/lists/*
COPY --chmod=755 deploy/standalone/train-aot.sh /usr/local/bin/train-aot.sh

FROM aot-base AS train-standalone
ARG ENABLE_AOT=true
COPY --from=extracted /opt/zooway/gateway /opt/zooway/gateway
RUN mkdir -p /opt/zooway/aot && \
    if [ "$ENABLE_AOT" = "true" ]; then /usr/local/bin/train-aot.sh standalone; fi

FROM aot-base AS train-cluster
ARG ENABLE_AOT=true
COPY --from=extracted /opt/zooway/control /opt/zooway/control
COPY --from=extracted /opt/zooway/protocol /opt/zooway/protocol
COPY --from=extracted /opt/zooway/gateway /opt/zooway/gateway
RUN mkdir -p /opt/zooway/aot/control /opt/zooway/aot/protocol /opt/zooway/aot/gateway && \
    if [ "$ENABLE_AOT" = "true" ]; then /usr/local/bin/train-aot.sh cluster; fi

# --- Target 1: Standalone Control service (3-process cluster, dedicated 2C4G) ---
FROM runtime-base AS control
WORKDIR /opt/zooway
COPY --from=extracted /opt/zooway/control /opt/zooway/control
COPY --from=train-cluster /opt/zooway/aot/control/ /opt/zooway/
COPY --chmod=755 deploy/standalone/start-service.sh ./start-service.sh
RUN printf '2560m\n' > /opt/zooway/default-heap
ENV SERVER_ADDRESS=0.0.0.0 \
    ZOOWAY_LOG_DIR=/var/lib/zooway/logs
USER 10001:10001
EXPOSE 8081
STOPSIGNAL SIGTERM
ENTRYPOINT ["/opt/zooway/start-service.sh", "/opt/zooway/control/application.jar"]

# --- Target 2: Standalone Protocol service (3-process cluster, dedicated 2C4G) ---
FROM runtime-base AS protocol
WORKDIR /opt/zooway
COPY --from=extracted /opt/zooway/protocol /opt/zooway/protocol
COPY --from=train-cluster /opt/zooway/aot/protocol/ /opt/zooway/
COPY --chmod=755 deploy/standalone/start-service.sh ./start-service.sh
RUN printf '2560m\n' > /opt/zooway/default-heap
ENV SERVER_ADDRESS=0.0.0.0 \
    ZOOWAY_LOG_DIR=/var/lib/zooway/logs
USER 10001:10001
EXPOSE 8082
STOPSIGNAL SIGTERM
ENTRYPOINT ["/opt/zooway/start-service.sh", "/opt/zooway/protocol/application.jar"]

# Shared web front-door base (Nginx + Portal & Control Vue 3 static sites).
FROM runtime-base AS web-base
RUN apt-get update && \
    apt-get install -y --no-install-recommends nginx-light && \
    rm -rf /var/lib/apt/lists/* && \
    mkdir -p /etc/nginx/monitoring.d /srv/www/portal /srv/www/control && \
    chown -R 10001:10001 /var/lib/nginx /var/log/nginx
WORKDIR /opt/zooway
COPY --from=sites /src/portal-fe/dist/ /srv/www/portal/
COPY --from=sites /src/control-fe/dist/ /srv/www/control/
COPY --chmod=644 deploy/standalone/nginx.conf /etc/nginx/nginx.conf
COPY --chmod=755 deploy/standalone/start.sh ./start.sh
# Vite copies public files with their source mode. Check the actual reader even for umask 077 builds.
USER 10001:10001
RUN test -r /etc/nginx/nginx.conf && test -r /srv/www/portal/favicon.svg && test -r /srv/www/control/favicon.svg
USER root
ENV ZOOWAY_LOG_DIR=/var/lib/zooway/logs
EXPOSE 8088
STOPSIGNAL SIGTERM

# --- Target 3: Standalone Gateway + UI + Nginx (3-process cluster, dedicated 2C4G) ---
FROM web-base AS gateway
COPY --from=extracted /opt/zooway/gateway /opt/zooway/gateway
COPY --from=train-cluster /opt/zooway/aot/gateway/ /opt/zooway/
RUN printf '2560m\n' > /opt/zooway/default-heap
ENV SERVER_ADDRESS=0.0.0.0 \
    GATEWAY_CONTROL_MODE=remote \
    GATEWAY_PROTOCOL_MODE=remote
USER 10001:10001
ENTRYPOINT ["/opt/zooway/start.sh"]

# --- Target 4 (default): All-in-one standalone Zooway (co-located PG 2C4G default; override to 2560m with external PG) ---
FROM web-base AS app
COPY --from=extracted /opt/zooway/gateway /opt/zooway/gateway
COPY --from=train-standalone /opt/zooway/aot/ /opt/zooway/
RUN printf '1536m\n' > /opt/zooway/default-heap
USER 10001:10001
ENTRYPOINT ["/opt/zooway/start.sh"]
