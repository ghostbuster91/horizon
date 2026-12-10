# Horizon — one image, both roles. Pick the role with the command:
#
#   podman run ... horizon api      # GraphQL / OAuth HTTP server on :8080
#   podman run ... horizon worker   # ingest worker, stale-job reaper, snapshot GC
#
# (and the admin commands: `repo register`, `token issue|list|revoke`, `upload`).
# Not `horizon indexer` (ADR 0037): it needs a JDK and scip-java, which this image has not.
# Configuration is HORIZON_* environment variables, as in the README; JVM flags go in
# JDK_JAVA_OPTIONS (the runtime image has no shell, so there is no launcher script).
#
# Build:  podman build -t horizon .     (or docker build; BuildKit cache mounts are used)

# Pinned by digest as well as tag: the tag is rebuilt in place upstream, the digest is not.
ARG JDK_IMAGE=docker.io/library/eclipse-temurin:21.0.13_9-jdk-noble@sha256:bc12ebd88ffa6dda0092940e179365b05aef8d813b867f9df5a1f168c9a44feb
# Runtime base: distroless's Java 21 image — Temurin's whole JRE (21.0.10 at this digest)
# with glibc, CA certificates and tzdata, and nothing else: no shell, no package manager.
# The whole JRE, not a jlinked one: a module the jars reach only by name (a TLS provider, a
# charset, `java.instrument` for a `-javaagent`) is invisible to jdeps, and a jlinked
# runtime missing one failed only at runtime, inside the image. Its JRE may trail the JDK
# above by a patch release; both are Java 21, which is all the bytecode needs.
ARG RUNTIME_IMAGE=gcr.io/distroless/java21-debian12:nonroot@sha256:7e37784d94dccbf5ccb195c73b295f5ad00cd266512dfbac12eb9c3c28f8077d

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
#
# `.sbtopts` is sbt's heap (`-J-Xmx4G`), read by the launcher from the working directory.
# Without it sbt runs on its default of 1 GB, which compiling `lsp`, `mcp` (a thousand
# generated sources between them) and `ingest` at once fills: the build passed or died
# with `OutOfMemoryError: Java heap space` by which modules happened to overlap.
COPY build.sbt .sbtopts ./
COPY project/build.properties project/plugins.sbt project/*.scala project/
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
 && printf -- '-cp %s\nhorizon.cli.Main\n' "$(cat /tmp/cp)" > /opt/horizon/launch.args

FROM ${RUNTIME_IMAGE}

COPY --from=build /opt/horizon /opt/horizon

# Stateless: everything Horizon keeps lives in Postgres and S3, file contents included
# (ADR 0014), so there is no volume to mount.
ENV HORIZON_HTTP_PORT=8080 \
    JDK_JAVA_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

USER 65532:65532
WORKDIR /opt/horizon
EXPOSE 8080

# Exec form, java directly: the JVM is PID 1 and receives SIGTERM itself — the api and
# worker roles both shut down cleanly on it. Arguments after the image name follow the
# main class, so `podman run ... horizon api` runs `horizon.cli.Main api`.
ENTRYPOINT ["/usr/bin/java", "@/opt/horizon/launch.args"]
