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

Early implementation. The read side of the wire format is in place; nothing is wired up
end to end yet.

| Module | What it is |
|---|---|
| `modules/scip` | The SCIP wire vocabulary: symbol parsing, descriptors, package coordinates, and the two hash keys of [spec §2](docs/spec.md#2-domain-model) |
| `modules/scip-index` | Streaming reader for an aggregated `index.scip` — one document at a time, never the whole file *(notes §1, §6)* |
| `modules/db` | The Postgres schema: migrations for the symbol graph, the ingest control plane, and the two retention rules as views *(spec §3, §7)* |
| `modules/occurrence-blob` | Horizon's own persisted format for a document's occurrences — per-document symbol dictionary, delta-encoded ranges, zstd *(spec §3, tier 2)* |
| `modules/git` | Bare git mirrors read with JGit: where file contents come from, since indexes carry none *(spec §3, notes §4)* |
| `modules/object-store` | Occurrence blobs and raw uploads over any S3 API, including the presigned PUT that CI uploads through *(spec §3, §6)* |
| `modules/ingest` | An aggregated index becomes a snapshot: intern symbols, write definitions and postings, blobs to object storage, atomic flip to `ready` *(spec §4)* |

[spec §8](docs/spec.md#8-verification-plan) items 3 and 4 — the storage claims and the
stream layout — are verified by tests against a committed real index rather than taken on
trust. The measured figures, including where they only weakly support the claim, are in
[notes §10](docs/scip-notes.md).

Next: the ingest job queue — a Postgres table consumed with `SELECT … FOR UPDATE SKIP
LOCKED` — and the GraphQL control plane CI uploads through *(spec §4, §6)*. Object storage
is done: `modules/object-store` runs against a real S3 server in its tests, and ingest
keeps using an in-memory `ObjectStore` for its own suites because what they assert is what
the write path *records*, which needs no bucket.

## Building

```sh
nix develop          # sbt + JDK 21 + PostgreSQL 16 + Garage
sbt test
```

The devShell is not optional: the schema tests boot a throwaway Postgres cluster with
`initdb` and the object-store tests boot a throwaway Garage, and both fail rather than skip
when the binary is missing. If sbt was already running when you changed the flake, restart
it — the server keeps the environment it started with, which is exactly how the Garage
tests failed the first time they ran.

## Documents

| | |
|---|---|
| [docs/spec.md](docs/spec.md) | The specification: architecture, data model, API, auth, ingest, risks |
| [docs/scip-notes.md](docs/scip-notes.md) | What our indexer *actually* emits, with source references. Read this first — several points contradict the upstream SCIP docs and each one changes the design |

## Shape of the system

- **Scala 3 (JVM)**, sbt build
- **GraphQL** API (Caliban), with bulk index uploads going to object storage via
  presigned PUT rather than through GraphQL
- **PostgreSQL** for the symbol graph, **S3-compatible object storage** (Garage, or AWS)
  for per-document occurrence blobs and the raw uploads
- **Bare git mirrors** read with JGit for file contents (SCIP indexes carry no source
  text by default)
- **GHE OAuth** for humans, **GHE Actions OIDC** for CI uploads, authorization
  mirroring GHE's own per-user repo permissions

[scip]: https://github.com/scip-code/scip
[scip-java]: https://github.com/scip-code/scip-java
