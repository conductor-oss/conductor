#
# conductor:server - Conductor Server + UI
#
# Build args:
#   PREBUILT=true:  Skips both JAR and UI builds, uses pre-built artifacts (CI multi-arch)
#   SKIP_UI=true:   Skips only the UI build (E2E CI — tests serve UI from the host)
#   Default:        Builds JAR and UI from source (docker-compose, local dev)
#

# The builder stages below run on Debian + Temurin 25 (JDK). The shipped runtime (final stage)
# runs the Temurin 25 JRE on plain Alpine.
FROM debian:trixie-slim AS java-base

ARG TEMURIN_VERSION=25.0.5.0.0+8-0
ARG CA_CERTIFICATES_MIN_VERSION=20250419+deb13u1

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' ca-certificates)" ge "$CA_CERTIFICATES_MIN_VERSION" \
    && install -d -m 0755 /etc/apt/keyrings \
    && curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public -o /etc/apt/keyrings/adoptium.asc \
    && echo "deb [signed-by=/etc/apt/keyrings/adoptium.asc] https://packages.adoptium.net/artifactory/deb trixie main" > /etc/apt/sources.list.d/adoptium.list \
    && rm -rf /var/lib/apt/lists/*

FROM java-base AS jdk

# ARG values do not cross stage boundaries: TEMURIN_VERSION is declared in java-base above, so it
# must be re-declared here or ${TEMURIN_VERSION} expands empty and the pinned install fails. This
# only surfaces on the PREBUILT=false path (the publish uses PREBUILT=true), which is what
# docker-compose and a plain `docker build` use.
ARG TEMURIN_VERSION=25.0.5.0.0+8-0

RUN apt-get update \
    && apt-get install -y --no-install-recommends "temurin-25-jdk=${TEMURIN_VERSION}" \
    && rm -rf /var/lib/apt/lists/*

# ===========================================================================================================
# 0. Builder stage
# ===========================================================================================================
FROM jdk AS builder

ARG PREBUILT=false
ARG INDEXING_BACKEND=elasticsearch8

LABEL maintainer="Orkes OSS <oss@orkes.io>"

COPY . /conductor
WORKDIR /conductor

RUN if [ "$PREBUILT" = "true" ]; then \
      rm -rf server/build/libs && mkdir -p server/build/libs && \
      cp docker/server/libs/conductor-server.jar server/build/libs/conductor-server-boot.jar && \
      echo "Using pre-built server JAR"; \
    else \
      ./gradlew build -x test -x spotlessCheck -x shadowJar \
        -PindexingBackend=${INDEXING_BACKEND} \
        -Dorg.gradle.jvmargs=-Xmx2g \
        --no-daemon --no-parallel; \
    fi


# ===========================================================================================================
# 1. UI builder stage
# ===========================================================================================================
FROM node:22 AS ui-builder

ARG PREBUILT=false
ARG SKIP_UI=false

LABEL maintainer="Orkes OSS <oss@orkes.io>"

COPY ui-next /conductor/ui-next
WORKDIR /conductor/ui-next

RUN if [ "$SKIP_UI" = "true" ]; then \
      mkdir -p dist && echo "UI build skipped (SKIP_UI=true)"; \
    elif [ "$PREBUILT" = "false" ]; then \
      corepack enable && \
      pnpm install && \
      NODE_OPTIONS=--max-old-space-size=4096 pnpm build; \
    else \
      echo "Using pre-built UI assets"; \
    fi

# ===========================================================================================================
# 2. Final stage
# ===========================================================================================================
# Plain Alpine base + the Temurin JRE copied from the official image: same TCK-certified JVM,
# but the OS layer tracks the latest Alpine release directly (newest package fixes, fewer
# packages than the temurin image ships). Both tags float so each rebuild picks up the latest
# JVM patch and Alpine updates -- the point of this image is to stay current on OS/JVM CVEs.
# The healthcheck uses busybox wget (built in) instead of curl, keeping libcurl/libssh2 out.
# The builder stage pins its JDK for a reproducible bytecode target; the shipped runtime does not
# need to match that patch level (it only runs the compiled jar), so the two can drift.
FROM eclipse-temurin:25-jre-alpine AS jre

FROM alpine:3.25 AS runtime

ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:$PATH
COPY --from=jre /opt/java/openjdk /opt/java/openjdk

LABEL maintainer="Orkes OSS <oss@orkes.io>"

# nginx floor pinned above 1.30.6-r0: that build carried CVE-2026-113425 / -121810 / -123007 /
# -123633 / -123634 (all mail-proxy or HTTP/2-proxy paths, none of which this image's config uses,
# so real exposure is nil -- the floor just keeps a rebuild from silently regressing onto it).
# Alpine ships a fixed 1.30.7-r0 or newer, so a rebuild picks it up.
RUN apk -U upgrade --no-cache \
    && apk add --no-cache "nginx>1.30.6-r0" ca-certificates \
    && rm -f /etc/nginx/http.d/default.conf \
    && mkdir -p /run/nginx

# DO NOT REMOVE WHILE WE ARE RUNNING ALPINE!
# grpc-java (bundled via conductor-grpc-server) is not officially supported on Alpine/musl and
# recommends a glibc-based image. Its native netty bits can segfault the JVM at load time under
# musl. gcompat + libunwind provide the glibc-compat shims; startup.sh LD_PRELOADs them around the
# java invocation only (not nginx/busybox). Without these packages the preload paths would not
# exist and the dynamic loader would error.
RUN apk add --no-cache gcompat libunwind

FROM runtime AS final

# Make app folders
RUN mkdir -p /app/config /app/logs /app/libs

# Copy the compiled output to new image
COPY docker/server/bin /app
COPY docker/server/config /app/config
COPY --from=builder /conductor/server/build/libs/*boot*.jar /app/libs/conductor-server.jar

# Copy compiled UI assets to nginx www directory
WORKDIR /usr/share/nginx/html
RUN rm -rf ./*
COPY --from=ui-builder /conductor/ui-next/dist .
COPY docker/server/nginx/nginx.conf  /etc/nginx/http.d/default.conf

# Copy the files for the server into the app folders
RUN chmod +x /app/startup.sh

# Uses 127.0.0.1 (not localhost): busybox wget resolves localhost to ::1 first and does not fall
# back to IPv4 the way curl did, so localhost would fail against the IPv4-bound server.
HEALTHCHECK --interval=60s --timeout=30s --retries=10 CMD wget -q -O /dev/null http://127.0.0.1:8080/health || exit 1

CMD [ "/app/startup.sh" ]
ENTRYPOINT [ "/bin/sh"]
