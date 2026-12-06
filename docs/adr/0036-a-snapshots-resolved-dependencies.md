# 0036: A snapshot records its build's resolved dependencies, sent by `horizon upload`

- **Status**: Accepted

## Context

"Which repositories use library X at version Y" is the first question asked of a security
advisory. Horizon already records packages per snapshot, as `package_consumed_by`, but it
derives them from the symbols a snapshot's code references (spec §4). That answers a
different question. A library a repository only reaches transitively (log4j through a
framework) is never named in its code. Neither is one it declares and does not call, or
one it loads only at runtime (a JDBC driver, a logging backend). All of them are on the
classpath that ships. For an advisory, a missed repository is the costly mistake, and
`package_consumed_by` misses exactly the common case.

The build already resolved the full list. scip-java's build plugins write one
`*dependencies.txt` per project into the targetroot, as `group ⇥ artifact ⇥ version ⇥
path` lines (scip-notes §9). The Maven plugin writes every artifact resolved at `test`
scope; sbt's, `Compile` and `Test`'s external classpath (`Test` includes `Runtime`); the
Gradle plugin, every resolvable configuration. Each file also lists the project's own
coordinates, paired with a directory (its classes or source root) rather than a jar. The
versions are the resolved ones, after conflict resolution, which is what an advisory is
matched against. None of this is in `index.scip`: SCIP has no field for it.

Three ways to get it to the server were considered:

1. **Inside the uploaded index**, as a top-level field Horizon invents. One object, no
   protocol change. But the upload would no longer be a SCIP index whose fields all mean
   what SCIP says, and the field number is Horizon's guess at what SCIP will never use.
2. **A second presigned object**, as ADR 0014 considered for source text and rejected:
   a second PUT, finalize-time checks and retention for a second key.
3. **An argument of `createIndexUpload`.** A list of a few thousand short pairs, at
   most a few hundred kilobytes. That is control-plane metadata rather than the bulk bytes
   GraphQL is kept away from.

## Decision

**`horizon upload` sends the build's resolved dependency list as
`createIndexUpload(input: { dependencies })`. Ingest records it on the snapshot, and
`Query.packageDependents` answers from it alone.**

1. **The CLI reads scip-java's files, scoped ones first.** For sbt, scip-java's sbt
   plugin (the one `scip-java index` injects with `-Dsbt.global.plugins`) also writes
   `<project>.dependency-scopes.txt`: `group ⇥ artifact ⇥ version ⇥ scope`, the project's
   external dependencies only, each with the narrowest Maven scope sbt puts it in
   (`compile`: compile and runtime classpaths; `provided`: compile only; `runtime`;
   `test`: test only). It is named so that it does not end in `dependencies.txt`, which
   scip-java's own readers glob for. A targetroot that has scoped files is read from them
   alone. Otherwise (Maven, Gradle, an upstream scip-java) the CLI falls back to the
   `*dependencies.txt` files, which carry no scope. `--dependencies <path>` (repeatable)
   names a file of either kind, or a targetroot. Without the flag, the CLI reads the default
   targetroots, `target/scip-targetroot` and `build/scip-targetroot` under the source
   root. Every line becomes a package in
   Horizon's own naming, `maven/<group>/<artifact>` with its version, the same `package`
   row a symbol's coordinates name. From `*dependencies.txt`, the build's own coordinates
   are left out: any `group/artifact` that some file pairs with a directory is the build's
   own output, at whatever version a sibling project lists it. A package several projects
   resolve in different scopes keeps the one closest to shipping it, and no scope at all
   ranks first, since nothing says it is not shipped.
2. **No list is not an empty list.** An upload that sends no `dependencies` (an older CLI,
   an upload that bypassed the CLI, a build with no dependency files) has no list, and
   its snapshot says so (`snapshot.has_dependency_list = false`). An empty list is a
   build that resolved nothing. The CLI warns when it finds no files.
3. **Staged on the upload, recorded at ingest.** `createIndexUpload` writes the list to
   `index_upload_dependency`, in the transaction that creates the upload, so a list is
   recorded whole or not at all. The worker loads it with the upload. Ingest upserts the
   packages and writes `snapshot_dependency` before the visibility flip, for both
   snapshot kinds. A `release`'s list costs a few thousand rows and keeps "which
   releases shipped it" answerable later. `snapshot_dependency` is not
   `package_consumed_by`: it plays no part in release GC (`droppable_release_snapshot`)
   or in the onboarding queue (`unprovided_package`). A staged list is dropped by
   `SnapshotGc` once its upload's job is `ready` or `failed`, or the upload is abandoned.
   A requeued job is neither, so a retry still finds its list.
4. **Answered from each repository's default branch.** `packageDependents(name, version |
   atLeast/below)` counts the `ready` head of `refs/heads/<default_branch>`, the one
   snapshot per repository that ADR 0027 takes for cross-repository references. It
   reports the visible repositories whose list names the package at a matching version,
   each version with its scope, and how many visible repositories have no such snapshot
   with a list. `excludeScopes` leaves out a dependency in those scopes, never one without
   a scope. Those are unknown,
   never "not affected". Versions are compared with `VersionOrder`. The name is
   Horizon's `maven/<group>/<artifact>` or Maven's `<group>:<artifact>`. ACL filtering is
   in SQL, counts included (ADR 0013).
5. **Also an MCP tool**, `find_dependents`, and so a `horizon mcp find_dependents` command
   (ADR 0011): the question is asked from a terminal or by an agent triaging an advisory,
   rarely in an editor.

## Consequences

- An advisory's blast radius is one query, including transitive and runtime-only
  dependencies. `package_consumed_by` keeps its meaning, "the code references it", which
  is what reachability triage (find the call sites with `find_references`) builds on.
- **Scope is known for sbt builds only.** Maven's and Gradle's dependency files carry
  none, so there a library used only by tests is reported like a shipped one, and
  excluding the test scope does not hide it. That errs toward listing a repository, the
  safe direction for an advisory. Their plugins could write the same scoped file.
- **The scoped file needs Horizon's scip-java.** Upstream scip-java writes only
  `*dependencies.txt`, and the CLI falls back to it.
- **Only what scip-java's plugins write.** A non-JVM indexer, or a build that bypasses
  them, uploads no list until a reader for its own lockfile is added to the CLI. The
  server takes `name`/`version` pairs and does not care where they came from.
- **The list is the uploader's word**, exactly as the index is. Nothing on the server can
  check a build's classpath.
- **A newer CLI needs a newer server.** A server that predates `dependencies` rejects the
  argument. Deploy the server first.
- `isIndexed` (ADR 0030) lets CI skip an upload whose commit is already indexed. A commit
  first indexed by an older CLI therefore keeps no list, until the next commit.
- Anything new that records what a build depends on goes through the snapshot's list,
  and keeps "no list" distinct from "empty".
