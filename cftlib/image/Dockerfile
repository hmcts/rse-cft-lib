# The base of a team's single-pod cftlib preview image, published for each release as
# hmctsprod.azurecr.io/rse/cftlib:<version>. It holds a JDK, node for XUI, and the caches a boot of this release needs:
# the plugin and every service's jars in the Gradle cache, XUI checked out and built, and the embedded postgres binaries.
# A team's image copies its build into /app and compiles it there. Built from the cftlib directory.
FROM hmctsprod.azurecr.io/imported/eclipse-temurin:21

USER root
RUN apt-get update \
 && apt-get install -y --no-install-recommends git unzip xz-utils ca-certificates procps \
 && rm -rf /var/lib/apt/lists/*

# XUI is built and run on this node; its engines range needs a recent 24.
COPY --from=hmctsprod.azurecr.io/base/node:24-debian /usr/local/bin/node /usr/local/bin/node

RUN mkdir -p /app /tmp/cftlib-image && chown -R 1000:1000 /app /tmp/cftlib-image /home/ubuntu

ARG CFTLIB_VERSION
ENV HOME=/home/ubuntu \
    GRADLE_OPTS="-Xmx384m" \
    CFTLIB_VERSION=${CFTLIB_VERSION}

USER 1000
COPY --chown=1000:1000 gradlew /tmp/cftlib-image/
COPY --chown=1000:1000 gradle /tmp/cftlib-image/gradle
COPY --chown=1000:1000 image/project /tmp/cftlib-image
COPY --chown=1000:1000 image/warm.sh /tmp/warm.sh
RUN bash /tmp/warm.sh && rm /tmp/warm.sh

WORKDIR /app
