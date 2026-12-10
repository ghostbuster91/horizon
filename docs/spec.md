# Horizon — specification

Status: **draft, not yet implemented.** Architecture-level: decisions and their
rationale, with schema and API sketches rather than final DDL.

Read [scip-notes.md](scip-notes.md) first. It records what our indexer actually emits,
and several of those facts contradict the upstream SCIP documentation. References
below of the form *(notes §N)* point into it.

---

## 1. Problem and premise

GHE renders code as text. It cannot tell you where a symbol is defined when the
definition lives in another repository, and it cannot tell you who calls your library
across the organization.

SCIP can, because after aggregation every symbol string is fully qualified with its
package coordinates:

```
scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().
└ scheme  └ mgr └ package name            └ ver └ descriptors
```

A reference emitted while compiling repo A and the definition emitted while compiling
repo B are **the same string**. The cross-repo join is therefore string equality, not
a heuristic over names and import lists.

The indexers never perform that join themselves: `Index.external_symbols` is empty for
Java sources *(notes §2)*, so a reference to a dependency carries a symbol string and no
metadata whatsoever — no kind, no display name, no signature. **Horizon is the join.**
That is the entire product thesis, and it is also why there is no graceful degradation:
an unresolved symbol can display nothing but its parsed descriptors. Ingest stores the
last descriptor's name as such a symbol's `display_name`, until an index that defines it
gives the real one, so `searchSymbols` can find the JDK's `Date` by name (§6).

### Scope of v1

Navigation core: file contents, go-to-definition, find-references,
find-implementations, hover — within and across repositories, behind GHE SSO.

Out of scope: full-text/regex code search (point at [zoekt][zoekt] later), blame,
diffs, PR integration, a web frontend, non-JVM indexers. The design is
language-agnostic because SCIP is, and the index reader should accept upstream's packed
ranges *(notes §6)* so scip-typescript/scip-go cost nothing later — but only scip-java
is wired up. scip-go indexes have since been taken as well *(notes §17, ADR 0044)*.

### Decisions

| | |
|---|---|
| Deployment | Self-hosted, our GHE instance, many orgs, SSO |
| Language | Scala 3 (JVM), sbt build |
| Ingest | CI pushes `index.scip`, with source text filled in from its checkout (ADR 0014) |
| API | GraphQL |
| Authorization | Mirror GHE per-user permissions, live check + cache |
| Contents | Uploaded with the index, stored per document in S3 (ADR 0014) |
| Cross-repo key | Exact symbol (incl. version) for definitions; version-stripped for reference aggregation (§2) |
| Release tags | Indexed, definition-only, retained while consumed (§3) |
| Index granularity | One aggregated index per commit *(notes §15)* |

---

## 2. Domain model

| SCIP | Horizon |
|---|---|
| leading metadata-only `Index` | `snapshot` row (tool info, project root) |
| `Document` | `document` row + an occurrence blob in object storage |
| `Occurrence` with `roles & 1` | `definition` row — precise, in Postgres |
| `Occurrence` otherwise | coarse posting row + precise range inside the blob |
| `SymbolInformation` | `symbol` row (kind, display name, docs, signature) |
| `Relationship` | `symbol_relationship` row |
| `Index.external_symbols` | their relationships, as `symbol_relationship` rows of the snapshot; nothing else of them (ADR 0045) |

Terminology: a **snapshot** is one indexed commit of one repo. Reads only ever see
snapshots in status `ready`.

### Two keys per symbol

- **`symbol_hash`** — hash of the full symbol string, version included. Exact identity.
- **`symbol_key`** — hash of `(scheme, package_name, descriptors)` with the version
  **dropped**. The scheme is in it (ADR 0048): it is the one thing in a symbol string that
  says which language's indexer wrote it, so a schema's shape and the class generated for
  it, naturally the same descriptors in the same package, are two keys. Two indexers
  whose symbols should aggregate write one scheme, as scip-java does for Java, Scala and
  Kotlin.

A third digest is not a key anything is looked up by. **`name_key`** is the hash of
`(scheme, descriptors)` with no package in it: what a symbol is called inside its package.
A package can go by several names (ADR 0051), and two `symbol` rows of one `name_key`
whose packages are aliased are one symbol, which the `symbol_twin` view says by a join.
So following a symbol to its other names is SQL, and the hierarchy walk below stays one
recursive statement with the names inside it.

These are not primary-and-fallback. They serve **two different query directions**, and
conflating them is the mistake this section exists to prevent.

**Definition resolution → `symbol_hash`, exact.** We release internal libraries and
never consume SNAPSHOT versions, so a reference recorded in repo A names an
**immutable** artifact: `mylib 1.2.3` is the same bytes forever. When we have `1.2.3`
indexed, exact matching is simultaneously the most correct and the cheapest option — hash
the symbol string, hit `symbol`, follow to `definition`. No ranking, no version algebra,
and no exposure to the overload-renumbering hazard (§7), because the `(+N)` numbering
frozen into the `1.2.3` snapshot is precisely the numbering A compiled against.

This is why §4 indexes **release tags**, not only default-branch heads. Exact
resolution is worth nothing if the matching snapshot was garbage-collected.

**Reference aggregation → `symbol_key`, version-stripped.** "Who across the
organization calls `mylib Foo#bar()`" must *not* be exact. Callers are pinned to many
versions, and an answer fragmented into "40 callers on 1.2.3, 12 on 1.3.0, 3 on 1.4.0"
is useless for impact analysis — the question is about the API, not about one artifact.
The same applies to `java/lang/String#`, which would otherwise split across `jdk 17`
and `jdk 25`.

So the stripped key is the right key for `Symbol.references` and the wrong key for
`Symbol.definition`.

**A package can have several names** (ADR 0051). A library's builds for two Scala
versions or two platforms (`foo_3`, `foo_2.13`, `foo_sjs1_3`), and a registry's bundle
that carries a namespace's shapes, are the same code under package names a consumer's
symbols keep apart. A snapshot holds **aliases**, pairs of package names its upload stated
or its documents showed, and a repository states **copies**, an alias with both versions
("this package at this version carries that one at that version"). A symbol's names are
its own package and the packages aliased to it; the same scheme and descriptors under each
are computed when a query runs. Nothing stored is keyed by an alias.

### Resolution: "where is this defined?"

For a symbol referenced in snapshot `T`:

1. **Local first.** A definition inside `T` itself wins. This covers the overwhelming
   majority of lookups with zero cross-repo work.
2. **Stop on the sentinel.** If the package is `. .` *(notes §8)*, the symbol is
   repo-local and genuinely collides across repos — never join on it. Leaf
   repositories are the common case (§7), so this branch is hot, not exceptional.
   A build that states coordinates for code it never publishes gets here by its upload
   saying so (`--all-packages-local`, ADR 0053), never by Horizon working it out. Its
   packages arrive as **local packages**, `./<name>` with no version
   (`./maven/com.example/app .`), and a local package is the sentinel in every rule here
   and below: the repository is in its hash and its key, it is no `package` row, and
   nothing joins on it. The name stays so that two modules of one repository are two
   packages.
3. **Exact match on `symbol_hash`**, across release snapshots and default-branch heads
   alike. This is the hot path and the expected outcome: one hash lookup, no ranking.
   A hit here is **precise** — right overload, right signature, by construction. A
   snapshot is a release when its `kind` is `release` or it carries a `release_ref`
   (ADR 0050); a default branch's head is taken first, then the release indexed last.
   Missing that, the same lookup **under each package and version the symbol's own is
   stated to carry** (a copy, ADR 0051), which is exact too.
4. **Fall back to `symbol_key`** only when step 3 misses — the release predates our
   rollout, or the provider was onboarded later — under the symbol's own package **and
   every package aliased to it** (ADR 0051). Rank: highest version ≤ the requested
   one → else newest; among equal versions the symbol's own package first. Mark the
   result **approximate**: it may carry a drifted signature or a renumbered overload, or
   be another build, and the API says so rather than passing it off as exact.
5. **Filter by the viewer's ACL** (§5).

A symbol named by its string has no `T`, so step 1 does not apply, and a sentinel symbol
cannot be found at all: its hash has its repository in it. `symbol(text, in)` names the
repository, and the snapshot it names is then `T` (ADR 0053). Its relationships are read
from one snapshot too: `T`, or with no `T` the snapshot the definition resolved to.

Nothing survives ⇒ `definition: null`. Note that this is indistinguishable, from the
client's side, between "not indexed", "misconfigured build", and "you can't see it" —
deliberately, for the reason in §5. `Symbol.definitions` separately exposes every repo
and version that provides the symbol, so an approximate step-4 resolution never hides
what else was available.

### Locals

`local N` is document-scoped *(notes §7)*, so locals never enter the global `symbol`
table. They exist only inside the document's occurrence blob and are resolved within
the file.

---

## 3. Storage

**PostgreSQL 16+ as the source of truth; S3-compatible object storage for bulky
per-document payloads.**

### Why not a graph database

The queries look graph-shaped but aren't. Every one is a one-hop index lookup:
`position → symbol`, `symbol → definition`, `symbol → references`,
`symbol → implementations`. The only genuinely recursive query is walking a type
hierarchy over `Relationship.is_implementation`, which a Postgres recursive CTE handles
adequately at the depths real Java hierarchies reach.

Postgres buys transactional ingest, declarative partitioning, trigram indexes for
symbol-name lookup, and operational familiarity. Neo4j would buy deep traversal we
don't perform.

### Two-tier occurrence storage

A naive `occurrence` table is what kills designs like this — a large snapshot produces
tens of millions of rows and they are almost all uninteresting individually. So split
by access pattern:

**Tier 1 — coarse postings, in Postgres.** One row per `(symbol, document)`, not per
occurrence:

```sql
symbol_document(symbol_id, symbol_key, document_id, snapshot_id, repo_id,
                ref_count, has_definition)
```

This answers "which files reference this symbol, in which repos, how many times" —
which is exactly the grouped-by-file shape a references panel renders, and exactly what
a cross-repo impact query needs.

**Tier 2 — precise ranges, in object storage.** Each document's full occurrence list,
**re-encoded with a per-document symbol dictionary** so each occurrence references a
small local integer instead of repeating the full qualified symbol string
*(notes §10 — SCIP does no interning, and symbol text dominates index size)*, then
zstd-compressed. Fetched only when a file is opened, or when a file's group in a
references list is expanded.

Definitions stay fully precise in Postgres — there is at most one per symbol, so it
costs nothing.

`symbol_key` is **denormalized onto `symbol_document`** so that the cross-repo
"who references this library symbol" query is a single index range scan with no join
through `symbol`.

### Schema sketch

The DDL that implements this section is `modules/db/src/main/resources/db/migration`, and
it is more precise than the sketch below in a few places — key choices, the four
coordinates of an enclosing range, and the constraints that make the invariants of §7
executable. Where the two differ the migration says why in a comment.

```sql
repo(id, ghe_org, ghe_name, default_branch, visibility,
     UNIQUE(ghe_org, ghe_name))

snapshot(id, repo_id, commit_sha, ref, kind, release_ref, project_root,
         status, sentinel_ratio, indexed_at, from_protected_ref, kept_until,
         UNIQUE(repo_id, commit_sha))
    -- kind:   branch_head | release
    -- status: pending | ingesting | ready | superseded | failed
    -- from_protected_ref: GHE's word for the upload; decides what may replace it (ADR 0026)
    -- release_ref: the tag a branch head is also the release of (ADR 0050)
    -- kept_until: a release is kept one period at a time, and asked about when it passes
snapshot_tool(snapshot_id, name, version)
    -- what indexed it, one row per index its upload merged; describes, never keys (ADR 0049)
snapshot_package_alias(snapshot_id, name_a, name_b, inferred)   -- ADR 0051
package_copy(repo_id, name_a, version_a, name_b, version_b)     -- kept for the repository

document(id, snapshot_id, relative_path, language, git_blob_sha, line_count,
         occurrence_blob_uri, tracked, UNIQUE(snapshot_id, relative_path))
    -- tracked: git tracks the file at the commit; false for a generated source,
    --          null when the upload did not say (ADR 0046)

symbol(id, symbol_hash UNIQUE, symbol_text, symbol_key, name_key,
       pkg_name, pkg_version, descriptors,
       display_name, kind_num, is_sentinel_package)

definition(symbol_id, snapshot_id, document_id, sl, sc, el, ec,
           enclosing_sl, enclosing_el, documentation, signature_text)

symbol_document(symbol_id, symbol_key, document_id, snapshot_id, repo_id,
                ref_count, has_definition)

symbol_relationship(snapshot_id, from_symbol_id, to_symbol_id, flags)  -- 4 bools packed

package(id, name, version, UNIQUE(name, version))  -- manager is always 'maven'
package_provided_by(package_id, snapshot_id)
package_consumed_by(package_id, snapshot_id)
snapshot_dependency(snapshot_id, package_id, scope)  -- the build's resolved dependencies (ADR 0036)
index_upload_dependency(upload_id, name, version, scope)  -- staged until the worker records it
index_upload.untracked_paths text[]  -- staged likewise, for document.tracked (ADR 0046)
index_upload_tool(upload_id, name, version)                     -- staged likewise (ADR 0049)
index_upload_alias(upload_id, name_a, version_a, name_b, version_b)  -- and these (ADR 0051)

snapshot_warning(id, snapshot_id, kind, detail)
rejected_range(id, snapshot_id, document_id, occurrence_index, symbol_text, enclosing,
               start_line, start_character, end_line, end_character)
    -- ranges the reader dropped as describing no text, as the wire had them (ADR 0031)
```

Notes on the sketch:

- `kind_num` is the **numeric** SCIP kind. The enum has ~105 sparse values with
  aliases; mapping by name or ordinal is a trap *(notes §14)*.
- `package` has no `manager` column because it is always literally `maven`, even for
  the JDK *(notes §9)*. The discriminator is the name: `jdk` vs
  `maven/<group>/<artifact>` vs `.`.
- `sentinel_ratio` on `snapshot` is the fraction of the snapshot's own definitions
  carrying the `. .` package. It classifies a snapshot as leaf versus publishing (§7);
  it is not a health alarm.
- `kind` distinguishes the two retention profiles below. Both store the same data
  (ADR 0038, 0050), `package_consumed_by` included; the views that read consumption count
  the consumers that are heads. A branch head with a `release_ref` is both: when it stops
  being a head it stays `ready` and becomes that release.
- `package_consumed_by` is what a snapshot's *code references*; `snapshot_dependency`
  is what its *build resolved*, transitive and runtime-only dependencies included, as
  `horizon upload` sends it (ADR 0036). Only the second answers "who uses library X at
  version Y". `snapshot.has_dependency_list` keeps "no list" apart from an empty one.
- `symbol_relationship` is keyed by **snapshot**, unlike `symbol`. Relationships arrive
  per document, so without it the edges of every commit ever indexed would accumulate with
  nothing able to remove them, and the hierarchies of two versions of one library would
  blend together.

Indexes that matter: `symbol_document(symbol_key, repo_id)`,
`symbol_document(document_id)`, `definition(symbol_id)`, `symbol(symbol_key)`,
`symbol(name_key, pkg_name)`, and a trigram GIN on `symbol.display_name`.

Partition `symbol_document` by `repo_id` hash, so snapshot GC is a partition-local
delete rather than a table-wide vacuum storm.

### Two storage profiles, two retention rules

Because exact definition resolution (§2) targets immutable releases, Horizon stores two
kinds of snapshot with very different cost and lifetime.

**`branch_head` — full data, aggressively GC'd.** Everything: definitions, postings,
occurrence blobs. This is what people browse. Keep the latest `ready` snapshot per
branch plus the last K (default 3) on the default branch, and drop the rest.
Unbounded commit history is what makes this dataset explode, and nobody browses a
six-month-old commit. A branch's or pull request's latest snapshot does not stay for
good either: it is retired when GHE's webhook says the pull request closed or the branch
was deleted, or when nothing newer has arrived for 30 days. The default branch, a
release, and a ref GHE protects are exempt from that limit (ADR 0028).

**`release` — the same data, kept while it is depended on.** A release exists to answer
"where is this defined" for the version a caller was built against, and an exact jump
lands in it. So it keeps what a branch head keeps, definitions, postings, occurrence blobs
and source text, and navigation goes on from where the jump landed (ADR 0038). It was
definitions only at first, which made it small and made every such jump a dead end.

What a release does **not** record is `package_consumed_by`: its own dependencies would be
pinned by it for as long as it is kept, and would fill the onboarding queue (§7) with every
library an indexed library uses.

**GC for releases is consumption-driven, not count-based.** A release snapshot is
droppable exactly when no `ready` snapshot's `package_consumed_by` names its package
version. That is a precise rule derived from data, and it is the correct one — "keep the
last K releases" would break navigation for the one laggard service still pinned to
`1.0.4`.

Retain the raw uploaded `index.scip` for `release` snapshots indefinitely (they are
compact in object storage, and cheap compared to re-running CI on an old tag). A release
ingested before ADR 0038 has no occurrences, says so (`Document.definitionsOnly`), and
gets them when it is uploaded again.

**A library nobody uploads is a release too.** A Maven artifact an admin approved is
indexed from what it published, as a repository named `maven:<group>/<artifact>` whose
versions are its releases (ADR 0037, §7).

### Supporting stores

- **Object storage, S3-compatible** — occurrence blobs; plus the raw uploaded
  `index.scip`, retained 30 days for reingest and debugging and indefinitely for
  releases (§7). Implemented in `modules/object-store` with the AWS SDK v2, so AWS and a
  self-hosted store differ only by an endpoint and path-style addressing.

  This originally said MinIO. **Do not deploy MinIO**: nixpkgs marks it insecure —
  unfixed CVEs, abandoned upstream — and points at Garage or SeaweedFS instead. The
  tests run against **Garage**, which is also the recommendation: one binary, local
  disks, no object-storage cluster to operate, and it implements the two things we rely
  on beyond get and put — presigned PUT and prefix lifecycle expiration.

  The 30-day expiry is a **bucket lifecycle rule**, applied at startup by
  `Buckets.provision`, because it is the one retention rule here that is purely a
  function of age. Every other one — which snapshots to keep, when a release becomes
  droppable — is a question about rows and stays ours. The rule selects raw uploads by
  prefix, so the expiring and permanent ones live under different prefixes: a rule whose
  prefix stops matching the keys does not fail, it just never fires.
- **Source text in S3, one zstd object per repository and content**
  (`repos/<repo_id>/sources/<git_blob_sha>/<uuid>.zst`, a `source_text` row, and
  `document.source_text_id`/`source_uri`), for both snapshot kinds (ADR 0033).
  Indexes embed text only partially *(notes §4)*, so `horizon upload` fills in the rest
  from the CI checkout before uploading (ADR 0014). It also adds every other file git
  tracks at the commit, as documents with text only. There is no git mirror: Horizon
  never clones a repository, and keeps no state outside Postgres and S3. Documents with
  the same text share one object, so retention deletes an object once no document names
  it, not with a snapshot's prefix. (ADR 0003's mirrors, which this replaces, needed a
  volume and their own GHE credentials.)
- **No Redis in v1.** Sessions live in Postgres (so they're revocable), the ACL cache
  is in-process (a `Ref` per API process, ADR 0013). Add Redis when we run more than a couple of API replicas.

---

## 4. Ingest pipeline

One binary, two roles: `api` and `worker`. The job queue is a Postgres table consumed
with `SELECT … FOR UPDATE SKIP LOCKED`. No Kafka until that demonstrably hurts.

1. CI runs `scip-java index`, then uploads: `createIndexUpload` → presigned PUT →
   `finalizeIndexUpload` (§6). CI uploads on **two** triggers: default-branch pushes
   (→ `branch_head`) and **release tags** (→ `release`). The second is what makes
   exact resolution possible (§2) and is easy to forget when wiring up a repo.
2. A worker claims the job and:
   - Resolves or creates the `repo`.
   - **Stream-parses the message stream** *(notes §1)* with `CodedInputStream`, one
     `Document` at a time, so peak memory scales with the largest document rather than
     the index. Normalizes `Metadata.project_root` (`file:///abs/path`) against the repo
     root so all stored paths are repo-relative.
   - Per document: interns global symbols (batched upsert on `symbol_hash`), writes
     `definition` rows, aggregates occurrences into `symbol_document` postings, writes
     `symbol_relationship` rows; then re-encodes the occurrence list against a local
     symbol dictionary, zstd-compresses it, puts it to object storage, and records the
     `document` row with the git blob sha.
   - Derives `package_provided_by` from defined symbols' coordinates and
     `package_consumed_by` from referenced ones. A `release` snapshot records only the
     first (§3); in everything else it is ingested as a branch head is (ADR 0038).
   - Records the build's resolved dependency list the upload sent, if it sent one, as
     `snapshot_dependency`, for both kinds (ADR 0036).
   - Computes `sentinel_ratio` (§7). A high ratio is informational — an all-sentinel
     leaf repo is a normal, accepted upload.
3. **Atomic visibility flip.** Because every read filters `snapshot.status = 'ready'`,
   ingest can write freely and then flip the status in a single transaction. No staging
   schema, no long-running transaction, no half-visible snapshot.
4. Marks the previous snapshot for that branch `superseded`; GC runs per the retention
   rule.
5. **Idempotent on `(repo, commit_sha)`** — a commit has one snapshot, whatever indexed
   it (ADR 0049: `horizon upload` merges a job's indexes into one), and a re-upload
   replaces cleanly, which matters because CI retries. Two uploads do not replace
   (ADR 0026): a branch's, of a commit whose snapshot came from a protected ref, and a
   pull request's, of a commit another ref indexed. The snapshot stands, and the upload's
   job ends `ready` on it. Where a release is involved, replacing keeps both (ADR 0050):
   a tag's upload at a commit a branch indexed replaces the contents and keeps the
   branch's head, and a branch's upload at a release's commit takes the head and leaves
   the contents.

Each document's text is stored as its own object, and `git_blob_sha`/`line_count` are
computed from it. A document that arrives without text — the CLI could not find the
file in the checkout, or the upload bypassed the CLI — is a `missing_source_text`
snapshot warning, not a failure: the navigation data is still good, only the file's
text is missing.

An occurrence range that describes no text — a negative position, or an end before its
start — does not fail the job either (ADR 0031). The backwards span scalac writes for some
right-associative calls is read as the operator it selects *(notes §6)*. Any other is
dropped, with its occurrence or, for an enclosing range, alone: its document gets one
`malformed_range` warning, and every dropped range a `rejected_range` row. A range the
reader cannot decode at all still fails the job.

Document order in the stream is nondeterministic under parallel aggregation
*(notes §1)*, so ingest must not depend on it.

---

## 5. Authentication and authorization

### Humans — GHE OAuth with server-side sessions

OAuth 2.0 authorization code + PKCE against the GHE instance
(`/login/oauth/authorize` → `/login/oauth/access_token`), scopes `read:user`,
`read:org`, `repo`.

The user's GHE access token is **retained, encrypted** (AES-GCM),
because evaluating permissions *as that user* is the entire point of mirroring GHE.
It is sealed with a data key that is itself stored wrapped by a master key in AWS KMS (or,
without one, by a key from the environment), names the data key that sealed it so keys can
be rotated, and is bound to its `session` row so it cannot be moved to another (ADR 0024).

A session is an opaque 256-bit id in an `HttpOnly; Secure; SameSite=Lax` cookie, backed
by a Postgres `session` table. Deliberately **not** a JWT: we need instant revocation
when someone loses access to a repo, and a self-contained token can't give us that.

Every session lasts 24 hours, a browser's and `horizon login`'s alike (ADR 0022). A
session is not checked against GHE again while it lives, so that is how long someone
removed from GHE keeps the `internal` repositories it shows.

If the GHE instance fronts OAuth with SAML or OIDC SSO, that is transparent to us — GHE
enforces it during the authorize step. Horizon implements no identity provider of its
own.

### CI uploads — GHE Actions OIDC, no shared secrets

CI presents the OIDC token minted by GHE Actions. Horizon validates it against the GHE
OIDC JWKS and authorizes an upload for **exactly** the repository named in the
`repository` claim. No long-lived credentials exist anywhere, and a compromised job can
only poison its own repo's index.

Within that repository, the token also says *which* upload it is for (ADR 0025). The
upload's commit and ref must be the token's `sha` and `ref`, the ones GHE started the job
for, so a job on one branch cannot upload as another branch's head. A pull request's job
is the exception for the commit: GHE starts it for the merge commit, and the head commit
worth indexing has no claim, so its upload is held to the pull request's ref
(`refs/pull/N/merge`) and to `branch_head`, and its commit is taken on its word.

`ref_protected` is recorded with the snapshot (ADR 0026). A commit can be on many refs and
a snapshot's key has no ref in it, so what a protected ref uploaded is replaced only from
a protected ref or a tag, not by a job on a branch that points at the same commit. A pull
request's upload replaces only its own pull request's snapshot.

This is about one CI job passing for another. Uploads by hand and by upload token name
their own commit and ref, and are trusted to.

One exception to "exactly the repository in the claim": a **sync repository**, which
indexes the rest of its organization on a schedule (ADR 0029). An organization's owner
makes a repository one by installing Horizon's own sync App on it, for selected
repositories only, and installs Horizon's reader App on all repositories. A token from the
sync repository's default branch, not from a pull request, then covers uploads for any
repository GHE puts in the same organization (by GHE's ids). Horizon asks GHE as the sync
App whether the token's repository is one, caching the answer five minutes, and as the
reader App what the upload's repository is, so the job sends no GHE token. The upload's
commit and ref are the job's word, and it is never from a protected ref.

Fallback for non-Actions runners: Horizon-issued scoped tokens, stored as Argon2
hashes, bound to an explicit repo set, with an expiry.

A repository's visibility is never the uploader's word: the OIDC token's
`repository_visibility` claim, or GHE asked with a GHE token the upload brings (upload
tokens) or with the session of the human uploading, who must have push access, or GHE
asked as Horizon's reader App (sync repositories) (ADR 0018, 0029).

Where GHE is asked, the same answer gives `repo.default_branch`, which decides the
snapshot a repository is seen by from other repositories (ADR 0027). An Actions token has
no claim for it, so an Actions upload's `defaultBranch` is still the job's own word.

The same source says *which* repository it is: GHE's own id for it (`repository_id`, or
the `id` in GHE's answer), recorded as `repo.ghe_repo_id`. That id, not `org/name`, is a
row's identity (ADR 0023): a renamed repository keeps its row, a new repository under an
old name gets its own, and a private row is granted to whoever GHE grants that id.

### Authorization — per-user, cached, fail-closed

- **`repo.visibility` short-circuits the common case.** `public` repos need no check.
  `internal` repos need only a signed-in human, since GHE lets every enterprise member
  read them; anonymous callers and CI bearers do not see them (ADR 0015). Neither asks
  GHE, and in an enterprise that is most of the traffic.
- **For private repos**, resolve the viewer's accessible-repo set once per request via
  the GHE REST API (`GET /user/repos?visibility=private`), cached ~5 minutes per user,
  then filter in SQL against the resulting repo ids (ADR 0013). A row is matched to a
  grant by GHE's repository id, and by name only while no upload has given it one
  (ADR 0023).
- **Filtering happens in SQL, not after.** This includes counts: reporting
  "847 references" to a viewer who may only see three of them is itself a disclosure.
- **Unknown or expired ACL state denies.** A GHE outage makes Horizon show less, never
  more.
- **Between uploads, visibility can only tighten** (ADR 0021). GHE's `repository` webhook
  hides a repository GHE made more private or deleted; it never exposes one, because a
  delivery can be replayed. It also keeps a row's name in step with its repository's
  (ADR 0023), which changes what the row is called and not who may read it.

### The leak vector, stated explicitly

Cross-repo references are inherently a disclosure channel: "`secret-org/thing` calls
your API" is information, independent of any source code. Rules that follow:

- Never reveal a repo name, file path, or reference count for a repo the viewer cannot
  read.
- A definition resolved into an invisible repo is returned as `definition: null`, not
  as an error and not as a redacted placeholder — error codes and placeholders both
  confirm existence.

---

## 6. GraphQL API

Navigation and the ingest control plane are GraphQL. **Bulk bytes never go through
GraphQL.**

### Navigation

```graphql
type Query {
  viewer: User!
  repository(owner: String!, name: String!): Repository
  repositories(first: Int, after: String, query: String): RepositoryConnection!
  # A raw SCIP symbol string. With `in`, asked about in that repository's snapshot, as a
  # position in one of its files asks (ADR 0053): what names a symbol of the sentinel
  # or of a local package.
  symbol(text: String!, in: SymbolRepositoryInput): Symbol
  # An admin's (ADR 0037): Maven libraries indexed code uses and nothing provides, and
  # the ones approved for indexing.
  unindexedArtifacts(query: String, first: Int): [UnindexedArtifact!]!
  approvedArtifacts: [ApprovedArtifact!]!

  # includeUndefined: also symbols no snapshot defines (the JDK's, a third-party
  # library's) that a snapshot the viewer can read references. Off by default.
  searchSymbols(query: String!, first: Int, includeUndefined: Boolean): SymbolConnection!

  # Repositories whose default branch's build resolves the package (ADR 0036): `name` is
  # `maven/<group>/<artifact>` or `<group>:<artifact>`; `version`, or a range
  # `atLeast`..`below`. Also counts visible repositories with no dependency list.
  # Each version comes with its DependencyScope (COMPILE | RUNTIME | PROVIDED | TEST),
  # null where the build tool gave none; `excludeScopes` never hides a null one.
  packageDependents(name: String!, version: String, atLeast: String, below: String,
                    excludeScopes: [DependencyScope!],
                    first: Int, after: String): PackageDependentConnection!

  # Packages that indexed repos depend on but no indexed snapshot provides,
  # ranked by consumer count: the data-driven onboarding queue (§7).
  unprovidedPackages(first: Int, after: String): UnprovidedPackageConnection!
}

type Repository {
  owner: String!   name: String!
  defaultBranch: String!   visibility: Visibility!
  snapshot(revision: String): Snapshot    # sha / branch / tag; defaults to branch HEAD
  # first of `commits` (≤ 256, in order) with a ready snapshot — an editor's HEAD
  # ancestry → the newest indexed commit its checkout descends from (ADR 0010)
  nearestSnapshot(commits: [String!]!): Snapshot
  snapshots(first: Int, after: String): SnapshotConnection!
}

type Snapshot {
  commitSha: String!   kind: SnapshotKind!   ref: String!
  releaseRef: String     # the tag a BRANCH_HEAD is also the release of (ADR 0050)
  indexedAt: DateTime!   tools: [ToolInfo!]!   # for display; nothing is looked up by one
  tree(path: String): [TreeEntry!]!
  # several `tree`s in one statement, "" for the root, in the order asked (≤ 64): every
  # directory above a file, for an editor showing it in the repository's tree
  trees(paths: [String!]!): [TreeListing!]!       # TreeListing { path, entries }
  files(query: String!, first: Int): [String!]!   # indexed paths containing `query`
  document(path: String!): Document
  provides: [Package!]!
  consumes: [Package!]!
  sentinelRatio: Float!            # share of own definitions lacking coordinates (§7)
  warnings: [SnapshotWarning!]!    # e.g. a document uploaded without its text (§4)
}

type Document {
  path: String!   language: String
  text: String!                                   # uploaded with the index (ADR 0014)
  tracked: Boolean    # false: the build wrote it, no code host has it; null: unknown (ADR 0046)
  hostUrl: String     # the file's page on its code host; null when there is none (ADR 0047)
  # viewport-scoped; in a document without a blob (a `release`), its definitions
  occurrences(startLine: Int, endLine: Int): [Occurrence!]!

  # position-keyed conveniences, LSP-flavoured. In a document without a blob (a
  # `release`), the position is matched against its definitions instead (ADR 0010).
  symbol(line: Int!, character: Int!): Symbol     # null: nothing at the position
  hover(line: Int!, character: Int!): Hover
  definition(line: Int!, character: Int!): [Location!]!
  references(line: Int!, character: Int!,
             first: Int, after: String, scope: ReferenceScope,
             excludeRepository: RepositoryRefInput): ReferenceConnection!
  implementations(line: Int!, character: Int!, first: Int, after: String,
                  excludeRepository: RepositoryRefInput): LocationConnection!
}

type Occurrence {
  range: Range!                    # 0-based, end-exclusive (notes §6)
  symbol: Symbol!
  isDefinition: Boolean!           # roles & 1 — the only role we have (notes §5)
  enclosingRange: Range
}                                  # no syntaxKind: we have none (notes §3)

type Symbol {
  text: String!                    # the full SCIP symbol string
  displayName: String   kind: SymbolKind   package: Package
  documentation: [String!]!   signature: String

  definition: Location             # resolved per §2; null if absent or invisible
  definitions: [Location!]!        # every repo/version providing it
  # EXACT (step 3) or APPROXIMATE (step 4 version fallback) — never silently conflated
  resolution: ResolutionPrecision!
  # excludeRepository: leave one repo out of counts and paging alike — an editor that
  # already answers for its own repo asks only for the rest (ADR 0010)
  references(first: Int, after: String, scope: ReferenceScope,
             excludeRepository: RepositoryRefInput): ReferenceConnection!
  implementations(first: Int, after: String,
                  excludeRepository: RepositoryRefInput): LocationConnection!
  relationships: [Relationship!]!
}

input RepositoryRefInput { owner: String!  name: String! }   # case-insensitive
# `Query.symbol`'s `in`: a repository, and the snapshot of it as `Repository.snapshot`
# reads `revision`, the default branch's head without one.
input SymbolRepositoryInput { owner: String!  name: String!  revision: String }

# DOCUMENT and REPOSITORY are answered from the snapshot the question is asked in.
# ORGANIZATION and GLOBAL count each repository once, from its default branch's head:
# a branch or pull-request snapshot repeats most of what `main` has (ADR 0027).
enum ReferenceScope { DOCUMENT, REPOSITORY, ORGANIZATION, GLOBAL }

type ReferenceConnection {
  totalCount: Int!
  groups: [FileReferenceGroup!]!   # tier-1 postings: repo, path, count
  nodes: [Location!]!              # tier-2 precise ranges, paged, decoded from blobs
  pageInfo: PageInfo!
}

type Location {
  repoOwner: String!  repoName: String!  path: String!  range: Range!
  commitSha: String!  ref: String       # the revision it was resolved against
  hostUrl: String     # its line on the repo's code host; null: no page there (ADR 0047)
  horizonUrl: String! # its line in Horizon's viewer, /view/<owner>/<name>/<commit>/<path>
}
```

Two deliberate shapes:

- `occurrences(startLine, endLine)` is **viewport-scoped**. A 5000-line file's full
  occurrence list is not first-paint payload.
- `ReferenceConnection` exposes `groups` *and* `nodes`, mirroring the two storage tiers
  (§3): the grouped file list is cheap and comes from Postgres; precise ranges are
  decoded from blobs only on expand.

`Occurrence.syntaxKind` is absent from the schema rather than present-and-always-null,
because we have no highlighting data at all and never will from this indexer
*(notes §3)*. Highlighting is the frontend's job.

### Ingest control plane

```graphql
mutation createIndexUpload(
  input: { repo: RepoInput!, commitSha: String!, ref: String!,
           kind: SnapshotKind!,   # BRANCH_HEAD | RELEASE — drives retention (§3)
           sizeBytes: Int!,
           tools: [ToolInput!],    # what made each merged index: { name, version } (ADR 0049)
           gheToken: String,       # upload tokens only: GHE says the visibility (ADR 0018)
           dependencies: [PackageInput!],   # the build's resolved list (ADR 0036)
           untrackedPaths: [String!],       # indexed files git does not track (ADR 0046)
           packageAliases: [PackageAliasInput!] }  # { name, alias, version, aliasVersion }
                                                   # names that are one package (ADR 0051)
): IndexUpload!                    # → { uploadId, presignedPutUrl, expiresAt }

mutation finalizeIndexUpload(uploadId: ID!): IngestJob!

query ingestJob(id: ID!): IngestJob   # queued | running | ready | failed, + progress
                                      # `snapshot` is null for a CI bearer (ADR 0020)

query isIndexed(                      # would this upload find its snapshot there? (ADR 0030)
  input: { repo: { owner, name }, commitSha, ref, kind, gheToken }
): Boolean!                           # authorized as createIndexUpload; ready snapshot of
                                      # that repo and commit, with that ref and kind, or
                                      # a head that carries that tag's release

mutation markRelease(                 # the commit's branch snapshot is this tag's release,
  input: { repo: { owner, name }, commitSha, ref,     # with no index built (ADR 0050)
           packages: [{ name, version }], version, gheToken }
): Boolean!                           # a tag's job, or the default branch's for its own
                                      # head; true when the snapshot provides what the
                                      # release publishes, and now carries the tag
```

CLI: `horizon upload --index index.scip --commit $SHA` (`--index` once per indexer, merged
into one), and `horizon indexed` with the same options, less the index, to skip the build
when the commit is already indexed; with `--packages` or `--release-version` it asks for
the release mark instead. The hundreds-of-megabyte index
goes straight to object storage over the presigned URL; GraphQL only performs the
handshake. Job status is polled, not subscribed.

An artifact indexer (ADR 0037) has its own four, opened by an upload token of the
`artifacts` scope and by nothing else:

```graphql
mutation claimArtifactIndex: ArtifactIndexClaim   # the oldest job, held for 30 minutes; or null
                                                  # → { claimId, groupId, artifactId, version, attempt }
mutation createArtifactIndexUpload(
  input: { claimId: String!, commitSha: String!,  # the SHA-1 of the jar that was indexed
           sizeBytes: Int! }
): IndexUpload!                 # the repository, ref and kind come from the claim
mutation finalizeArtifactIndexUpload(claimId: String!): ArtifactIndexUploaded!
mutation failArtifactIndex(
  input: { claimId: String!, outcome: RETRY | FAILED | UNSUPPORTED, detail: String! }
): Boolean!
```

And an admin, to say which libraries are indexed at all: `approveArtifact`,
`revokeArtifactApproval` (`groupId`, `artifactId`) and `retryArtifactIndex` (with a
`version`).

`sizeBytes` is declared in the mutation but is deliberately **not** part of the URL's
signature: pinning the content length would make the URL fail for a client whose
estimate was a byte out, while the check that matters — the bytes that arrived are the
size that was declared — is one `stat` at finalize time, and catches a truncated upload
as well. The signature covers `host` and nothing else, which is what lets
`curl --upload-file` work with no further ceremony (tested in `modules/object-store`).

### Operational rules — not optional

An unconstrained GraphQL endpoint over a symbol graph is a denial-of-service surface.

- **Query complexity and depth limits**, enforced before execution.
- **Persisted queries** for the frontend; ad-hoc queries only for authenticated humans,
  at a lower rate limit.
- **Mandatory Relay cursor pagination** on every list. No unbounded `references`.
- **Batched resolvers are mandatory, not an optimization.** A single file view walks
  `[Occurrence] → Symbol → definition`, which fans out to thousands of lookups.

That last point is the main argument for **Caliban** as the GraphQL library: its
ZQuery-based `DataSource` batching addresses exactly this N+1, and it ships complexity
analysis and persisted-query support. Sangria would require hand-rolling the batching.

---

## 7. Unpublished repositories, and risks

### Unpublished repositories are a normal state, not a failure

A repository's own symbols only receive real maven coordinates when its build reports
them: the Gradle/Maven plugin writes the project's own publication coordinates
alongside its classes directory, and attribution happens by **classfile lookup**
*(notes §9, §11)*. A project with **no `maven-publish`** therefore emits
`scip-java maven . . …` for all of its own definitions *(notes §8)*.

That is expected and fine for **leaf repositories** — services and applications that
nothing else depends on, which is most of the estate. A leaf loses only *inbound*
linking: nobody can ask "who references this symbol" and reach into it. Everything
else still works:

- **Intra-repo navigation is unaffected.** Sentinel symbols are unique within a
  snapshot, so definition, references, and implementations all resolve normally inside
  the repo.
- **Outbound navigation is unaffected.** References *to* dependencies carry those
  dependencies' real coordinates, taken from the classpath — so a leaf service
  navigates into every library it uses, which is the main thing its developers want.

So Horizon does **not** treat a high sentinel ratio as an error, and must not reject or
warn on an all-sentinel upload — that would fire on every service we have.

**A build can state coordinates for code it never publishes** (ADR 0053). sbt does for
every project, and a module many repositories declare from one template then has the same
coordinates in each, over different code: real-looking coordinates that behave like the
sentinel. `horizon upload --all-packages-local` says the repository publishes nothing, and
the CLI writes every package its indexes define as a local package (`./<name>`, §2 step
2), so such a repository is the leaf the rest of this section describes, with its modules
still told apart. Horizon never infers it from two repositories providing one package:
that is also what a library indexed from its jar and from its repository looks like.

Two requirements survive this, and the first becomes *more* important rather than less:

1. **Sentinel symbols must be keyed by `(repo, symbol)`, never by symbol alone**
   *(notes §8)*. Two unrelated leaf repos genuinely emit identical strings for
   identically-named classes. Getting this wrong does not degrade navigation, it
   produces **wrong** navigation — jumping to a definition in some other team's
   service. Since leaf repos are the common case, this is a correctness invariant with
   its own test, not an edge case.
2. **Onboarding gaps should be derived from data, not from build config.**
   `package_consumed_by` records every package some indexed snapshot depends on;
   `package_provided_by` records what we actually have. The difference — *packages
   consumed by indexed repos but provided by no indexed snapshot* — is a precise list of
   what to onboard next, rankable by consumer count. This is strictly better than
   auditing build files, because it only ever names a repo whose absence is actually
   costing someone a link.

   Two exclusions keep the list actionable: only `ready` snapshots count on either side,
   so the list agrees with what navigation can actually reach, and the **JDK is omitted**.
   It is consumed by everything and provided by nothing by construction, so it would
   otherwise sit permanently at the top of a queue whose whole purpose is to be worked
   through.

**The queue can be worked through without the library's repository** (ADR 0037). For a
Maven artifact, what it published is enough: its sources jar compiled against its
dependencies, or for Scala 3 the TASTy in its binary jar. An admin (a GHE login in
`HORIZON_ADMIN_LOGINS`) sees the queue across all repositories as `unindexedArtifacts` and
approves artifacts, each approval covering every version in use now and later, and the
library's other builds for other Scala versions and platforms, which the indexer finds in
its repositories and whose uploads state them as one package (ADR 0052).
`horizon indexer`, a third role that holds a token and nothing else of Horizon's, claims
each version, fetches it from the Maven repositories it was given (Maven Central unless
told otherwise, since what it fetches becomes readable by every signed-in person), indexes
it and uploads it as a release of `maven:<group>/<artifact>`. Our own libraries are better
served by their repositories uploading; this is for the ones that never will.

`sentinel_ratio` is retained per snapshot, but as a **classification** signal (leaf
versus publishing) rather than a health alarm. It earns its keep in exactly one
genuinely broken case: a repo that other repos consume, yet that provides nothing.

### Risks

- **Release coverage is the load-bearing dependency.** Exact resolution only works for
  releases we actually indexed, so a repo that publishes without uploading a tag index
  degrades all of its consumers to approximate step-4 resolution. This replaces the old
  build-configuration worry as the thing onboarding must get right, and
  `Query.unprovidedPackages` surfaces it from consumption data.
- **Overload renumbering** *(notes §12)*. SCIP disambiguates overloads positionally
  (`()`, `(+1)`, `(+2)`…) with no parameter types in the symbol, so inserting an
  overload — or flipping a method to `static`, since statics sort last — renumbers its
  siblings. **Mostly neutralised by exact resolution** (§2): a reference to
  `mylib 1.2.3 Foo#bar().` resolves into the immutable `1.2.3` snapshot, whose
  numbering is by definition the numbering the caller compiled against. Two residues
  remain. (a) Step-4 approximate resolution can land on a renumbered sibling — hence
  `ResolutionPrecision`. (b) Version-stripped **reference aggregation** merges `(+N)`
  families across versions, so for an overloaded method "who calls this" can mix
  callers of what are really two different methods. We can detect exactly when this is
  possible — the `(+N)` family shape is visible in `definition` across versions — so
  flag those reference lists rather than silently merging. Note we *cannot* repair it:
  A's index records the symbol string and no signature at all *(notes §2)*, so the
  information needed to tell the overloads apart was never written down.
- **Position encoding is formally unspecified** *(notes §6)*. Characters are UTF-16
  code units by javac convention only. Non-BMP source will mis-highlight.
- **File contents are whatever the uploader sent** (ADR 0014). An uploader authorized
  for a repository could always misrepresent its symbols; it can now misrepresent its
  text too. A file the CLI could not find has no text at all.
- **Index size is dominated by un-interned symbol strings** *(notes §10)*. The
  symbol-dictionary re-encoding in §3 is load-bearing for storage cost, not a
  micro-optimization.

---

## 8. Verification plan

The premise in §1 is falsifiable, so test it before building anything.

1. **Prove the exact cross-repo join.** Index a released internal library at its tag,
   then index a consumer that depends on that exact version. Confirm the **full symbol
   strings are byte-identical** between the consumer's reference and the library's
   definition — version included. This is the premise of §2 step 3; everything else is
   a fallback. If it fails, §2 needs rework. *Done, with a caveat — see
   [notes §9](scip-notes.md#the-classfile-map-is-build-global-and-last-put-wins). On a
   real pair (zinc v2.1.0 → sbt) the strings are byte-identical wherever the indexer
   attributed the package correctly, and resolve `EXACT` end to end through GraphQL
   (314 of 315 symbols, 69 of 69 samples). This needed indexer fixes: its build-global
   classfile map used to mislabel a large share of references in multi-project builds.
   sbt builds are now attributed per project, with cross-built shared sources described
   by the build on the default Scala version; Gradle and Maven builds are attributed per
   project only where a project's output directory identifies it.*
2. **Verify sentinel isolation.** Index two unrelated repos that both contain an
   identically-named class with no `maven-publish`, and confirm their `. .` symbols do
   **not** cross-link (§7, requirement 1). This is the correctness invariant that
   replaced the old onboarding risk, and leaf repos make it the common path. *Done on
   synthetic indexes: `CrossRepoEndToEndSuite` in `modules/api` uploads two leaf repos
   through the worker and checks over GraphQL that neither resolves into the other.*
3. **Validate the tier-1 compression claim** (§3): count total occurrences versus
   distinct `(symbol, document)` pairs in a real index, and measure the
   symbol-dictionary win on one large document. *Done, with a caveat — see
   [notes §10](scip-notes.md). The direction of both claims holds on real indexer output;
   the tier-1 magnitude (1.82×) is measured over minimized test files and says little
   about a monorepo, so it is weak confirmation rather than strong.*
4. **Confirm the stream layout** *(notes §1)* by parsing a real `index.scip`
   incrementally and checking the document count against a whole-message parse.
5. **Confirm the GHE surface** that §5 depends on: an OAuth app can be created,
   `viewer.repositories` exists on our GHE version, and Actions OIDC is enabled.
6. **Keep [scip-notes.md](scip-notes.md) honest.** Every claim there carries a source
   reference; re-check them whenever the indexer is upgraded.

[zoekt]: https://github.com/sourcegraph/zoekt
