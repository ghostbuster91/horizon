# 0034: The client commands start from a class-data-sharing archive made at build time

- **Status**: Accepted

## Context

`horizon lsp`, `horizon mcp` and a one-shot `horizon mcp <tool>` are started by an editor
or an agent, and a cold JVM made each of them slow to answer: about 1.9 s from launch to
the LSP's `initialize` reply and 2 s for a one-shot tool call, on a quiet machine. The
one-shot call pays that on every call.

Scala Native was considered and rejected. Neither the client stack nor the binary would
port as they are. The client depends on JGit (`WorkspaceRepo`, and `LineMap`'s histogram
diff), which has no Native build. The binary is also one binary for every role (ADR 0008),
and the server roles depend on Caliban, the AWS SDK, Flyway, protobuf-java and logback.
Going Native would mean replacing JGit, shipping a second client-only binary, and adding
a native toolchain (clang, lld, s2n-tls) to the offline nix build. GraalVM `native-image`
would keep the JVM libraries but still adds a build step and reflection configuration.

## Decision

`nix build .#cli` dumps a static CDS archive of the classes an editor's and an agent's
session load, and its launcher starts the JVM with it (`derivation.nix`,
`nix/cds-archive.sh`). The archive is recorded from offline training runs: `--help`, an
LSP session and an MCP session started in a throwaway git checkout, and a one-shot tool
call. Each talks to a Horizon on a port that refuses connections, so its requests fail,
but the classes that make and fail them are loaded all the same. The run lists are merged
into one archive, and the build checks it with `-Xshare:on`, which refuses to start
without it. It halves startup (LSP `initialize` and exit 1.85 s → 0.9 s, a one-shot tool
call 2 s → 1 s, `--help` 0.93 s → 0.45 s).

The archive is made at build time, not by the launcher at first use
(`-XX:+AutoCreateSharedArchive`). An archive made at runtime has to be written to a cache
directory, and is raced by concurrent first starts. A file whose header was never written
(a writer killed mid-dump) is kept by the JVM and is never replaced: it silently disables
sharing for good. Nix gives the JDK and every jar a fixed path, which is what the archive
is checked against, so a build-time archive always matches.

The launcher also sends the JVM's own log to stderr (`-Xlog:disable
-Xlog:all=warning:stderr`). Its default is stdout, which is the protocol of `lsp` and
`mcp`. A mismatched archive is a warning there, not a failed start.

## Consequences

- Only the nix-built launcher, which is what the Neovim and Claude Code plugins run, has
  the archive. `sbt cli/stage`'s launcher and the Docker image (long-running server roles,
  where startup does not matter) start without one.
- The archive is about 90 MB of the package's closure, and matches only the jars it was
  dumped against. The build touches its own jars to the store's modification time (1)
  before dumping, because the archive checks it.
- A training run that fails fails the build. A new command that should start fast should
  get a step in `nix/cds-archive.sh`. Classes a run never loads still work, but are read
  from the jars as before.
- Moving to JDK 25 makes its AOT cache (JEP 483/515) available. It also keeps linked
  classes and method profiles, and would replace this archive.
