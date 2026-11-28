# Horizon

Cross-repository code intelligence for our GitHub Enterprise instance.

GHE renders code as text. It has no idea that `ImmutableList#of()` in one repo is the
same entity as the definition in another. Horizon ingests [SCIP][scip] indexes produced
in CI by [scip-java][scip-java], keeps bare git mirrors for file contents, and serves
precise navigation — go-to-definition, find-references, find-implementations, hover —
**across repository boundaries**.

The trick is that after aggregation every SCIP symbol string is fully qualified with
its package coordinates:

```
scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().
└ scheme  └ mgr └ package name            └ ver └ descriptors
```

A reference emitted in repo A and the definition emitted in repo B are *the same
string*. Cross-repo linking is therefore exact, not heuristic — and the indexers
themselves never do it, because `Index.external_symbols` is always empty. Horizon is
the join.

## Status

Early implementation. The SCIP symbol layer is in place; nothing is wired up end to end
yet.

| Module | What it is |
|---|---|
| `modules/scip` | The SCIP wire vocabulary: symbol parsing, descriptors, package coordinates, and the two hash keys of [spec §2](docs/spec.md#2-domain-model) |

Next: the streaming `index.scip` reader *(notes §1, §6)*, then the Postgres schema.

## Building

```sh
nix develop          # sbt + JDK 21
sbt test
```

## Documents

| | |
|---|---|
| [docs/spec.md](docs/spec.md) | The specification: architecture, data model, API, auth, ingest, risks |
| [docs/scip-notes.md](docs/scip-notes.md) | What our indexer *actually* emits, with source references. Read this first — several points contradict the upstream SCIP docs and each one changes the design |

## Shape of the system

- **Scala 3 (JVM)**, sbt build
- **GraphQL** API (Caliban), with bulk index uploads going to object storage via
  presigned PUT rather than through GraphQL
- **PostgreSQL** for the symbol graph, **S3/MinIO** for per-document occurrence blobs
- **Bare git mirrors** read with JGit for file contents (SCIP indexes carry no source
  text by default)
- **GHE OAuth** for humans, **GHE Actions OIDC** for CI uploads, authorization
  mirroring GHE's own per-user repo permissions

[scip]: https://github.com/scip-code/scip
[scip-java]: https://github.com/scip-code/scip-java
