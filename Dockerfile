# Horizon — one image, both roles. Pick the role with the command:
#
#   podman run ... horizon api      # GraphQL / OAuth HTTP server on :8080
#   podman run ... horizon worker   # ingest worker, stale-job reaper, snapshot GC
#
# (and the admin commands: `repo register`, `token issue|list|revoke`, `upload`).
# Configuration is HORIZON_* environment variables, as in the README; JVM flags go in
# JDK_JAVA_OPTIONS (the runtime image has no shell, so there is no launcher script).
#
# Build:  podman build -t horizon .     (or docker build; BuildKit cache mounts are used)

# Pinned by digest as well as tag: the tag is rebuilt in place upstream, the digest is not.
ARG JDK_IMAGE=docker.io/library/eclipse-temurin:21.0.13_9-jdk-noble@sha256:bc12ebd88ffa6dda0092940e179365b05aef8d813b867f9df5a1f168c9a44feb
# Runtime base: glibc, CA certificates, tzdata and the shared libraries a JVM links against,
# and nothing else — no shell, no package manager. The JVM itself is jlinked below.
ARG RUNTIME_IMAGE=gcr.io/distroless/java-base-debian12:nonroot@sha256:67e15cc1c11d598442145d9e32a127daa25358bb9f818d4df3c7dd1b67793c81

FROM ${JDK_IMAGE} AS build

# The sbt launcher, matching project/build.properties, checked against the release's
# published sha256 so a swapped tarball fails the build instead of running.
ARG SBT_VERSION=2.1.0
ARG SBT_SHA256=c26da34433ffa8a503682cc9b7d3789ed84305070b9f187948f0a41b82d76f10
RUN curl -fsSL -o /tmp/sbt.tgz \
      "https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz" \
 && echo "${SBT_SHA256}  /tmp/sbt.tgz" | sha256sum -c - \
 && tar -xzf /tmp/sbt.tgz -C /opt \
 && rm /tmp/sbt.tgz
ENV PATH="/opt/sbt/bin:${PATH}"

WORKDIR /src

# Dependencies first, in their own layer keyed on the build definition alone, so a source
# change does not re-resolve the world. The cache mounts keep coursier's and sbt's caches
# across builds without baking them into any layer.
COPY build.sbt ./
COPY project/build.properties project/plugins.sbt project/
RUN --mount=type=cache,target=/root/.cache \
    --mount=type=cache,target=/root/.sbt \
    sbt -batch update

COPY modules modules
# Stamped into the jars' version (build.sbt reads HORIZON_VERSION); CI passes the tag.
ARG HORIZON_VERSION=0.1.0-SNAPSHOT
RUN --mount=type=cache,target=/root/.cache \
    --mount=type=cache,target=/root/.sbt \
    HORIZON_VERSION="${HORIZON_VERSION}" sbt -batch cli/stage \
 && mkdir -p /opt/horizon \
 && cp -r target/out/jvm/scala-3.9.0/horizon-cli/universal/stage/lib /opt/horizon/lib \
 # The launcher script needs bash, which the runtime image lacks, so lift its exact
 # classpath (order included) and main class into a java @argfile instead.
 && sed -n 's/^declare -r app_classpath="\(.*\)"$/\1/p' \
      target/out/jvm/scala-3.9.0/horizon-cli/universal/stage/bin/horizon \
    | sed 's|\$lib_dir|/opt/horizon/lib|g' > /tmp/cp \
 && test -s /tmp/cp \
 && printf -- '-cp %s\nhorizon.cli.Main\n' "$(cat /tmp/cp)" > /opt/horizon/launch.args \
 && mkdir -p /out/mirrors

# A JVM cut down to the modules the app uses (`jdeps --print-module-deps` over lib/*.jar,
# plus jdk.crypto.ec, which TLS to GHE needs and jdeps cannot see: it is a service
# provider). About a third of the full JRE.
RUN jlink \
      --add-modules java.base,java.desktop,java.naming,java.security.jgss,java.security.sasl,java.sql,jdk.management,jdk.net,jdk.unsupported,jdk.crypto.ec \
      --strip-debug --no-header-files --no-man-pages --compress=zip-6 \
      --output /opt/jre

FROM ${RUNTIME_IMAGE}

COPY --from=build /opt/jre /opt/java
COPY --from=build /opt/horizon /opt/horizon
# Distroless's fixed `nonroot` user (65532:65532); there is no shell to mkdir with, so the
# mirror directory comes over from the build stage already owned by it.
COPY --from=build --chown=65532:65532 /out/mirrors /var/lib/horizon/mirrors

# The bare git mirrors are the one stateful thing Horizon keeps outside Postgres and S3
# (spec §3): mount a persistent volume here. Losing it costs a re-clone, not data.
VOLUME /var/lib/horizon/mirrors
ENV HORIZON_GIT_MIRROR_ROOT=/var/lib/horizon/mirrors \
    HORIZON_HTTP_PORT=8080 \
    JDK_JAVA_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

USER 65532:65532
WORKDIR /var/lib/horizon
EXPOSE 8080

# Exec form, java directly: the JVM is PID 1 and receives SIGTERM itself — the api and
# worker roles both shut down cleanly on it. Arguments after the image name follow the
# main class, so `podman run ... horizon api` runs `horizon.cli.Main api`.
ENTRYPOINT ["/opt/java/bin/java", "@/opt/horizon/launch.args"]
