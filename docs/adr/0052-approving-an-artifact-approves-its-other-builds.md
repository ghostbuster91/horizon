# 0052: Approving an artifact approves its other builds

- **Status**: Accepted. It widens what an approval of
  [0037](0037-maven-artifacts-are-indexed-as-releases.md) covers, and has an artifact's
  upload state the aliases of [0051](0051-package-aliases.md).

## Context

An admin approves an artifact, and every version of it in use is indexed (ADR 0037). A
Scala library is published once for each Scala version and platform it is built for:
`cats-core_3`, `cats-core_2.13`, `cats-core_sjs1_3`. Each is an artifact of its own, so
each is its own line on the admin's list, with its own approval and its own `repo` row.

Two things follow. An admin who means "index cats" has to find and approve every build
their code uses, and comes back for the next one when a Scala.js module starts using
it. And the builds, indexed one by one, are unrelated packages: a JVM consumer's
references and a Scala.js consumer's do not join, because nothing states that the names
are one package (ADR 0051). In a repository's own upload the build states it. An
artifact has no build to ask.

## Decision

1. **An approval is expanded, once, to the artifact's other builds.** The builds of a
   library share a name: the artifact id without the suffix of its platform and Scala
   version (`cats-core`, read by `cli.CrossBuild`, which knows sbt's and Mill's
   convention: `_sjs1`, `_native0.5`, then `_3`, `_2.13` or a full compiler version).
   The Maven repositories are asked which artifacts of the group start with that name,
   without any build's suffix, and those that read as builds of it are approved with
   the artifact, by the admin who approved it.
2. **The indexer asks, not the api.** Only `horizon indexer` is given Maven repositories
   (ADR 0037 item 9), and it asks exactly those, through Coursier's completion. Before
   asking for work it takes the approvals not expanded yet
   (`unexpandedArtifactApprovals`) and reports each one's base name and builds
   (`expandArtifactApproval`). Both are for the `artifacts` token only. An artifact whose
   repositories cannot be asked is left for the next round.
3. **The indexer says which artifacts exist, not what an admin meant.** The api takes a
   reported build only if its name is the base, or the base and a suffix after an
   underscore, and only for an artifact that is approved and whose own name starts the
   same way. So an indexer cannot have another library approved, and a build is never
   approved on account of an artifact nobody approved.
4. **An artifact that is nobody's build is only marked as asked about**: `guava` has no
   suffix and no base.
5. **Expansion happens once.** `artifact_approval.expanded_at` records that the
   repositories were asked; a build approved through another's expansion is not expanded
   again. So an admin may revoke one build and it stays revoked, and a build published
   later is approved by hand, or by revoking and approving again. Every approval from
   before this is expanded once, like a new one.
6. **The admin's lists show a library once.** `unindexedArtifacts` and
   `approvedArtifacts` still answer with artifacts, since an approval is an artifact's,
   and each carries `baseArtifactId`, the name it shares with the library's other builds
   (null for an artifact that is nobody's build). The panel draws a line per group and
   base: the builds in use under it, each with its versions, and one tick and one button
   that act on every build the line holds. Among the approvals a library is one line
   with its builds, revoked together or one at a time. The api reads the name with the
   same `CrossBuild` the indexer does, for display only: what an approval is expanded
   to is still what the repositories have.
7. **Every build in use is indexed from its own jar**, not one build standing in for the
   rest. A platform's own API exists only in that platform's build (`IO.fromPromise` is
   Scala.js's), and a build answered through an alias is answered `APPROXIMATE`. The
   admin's list keeps an aliased package that is not indexed for the same reason (ADR
   0051 decision 9). Only versions in use become jobs, so the builds nothing uses cost
   an approval row each and nothing else.
8. **The builds of one library are one package.** They are the approvals of one group
   and `base_artifact_id`. When an artifact's upload is created, the api states an alias
   between its package and each of its other approved builds' (`index_upload_alias`,
   ADR 0051), so the alias is held by the artifact's release and is in force while that
   release is one resolution reads. References and implementations then join across the
   builds; a definition under a build that is not indexed is answered from one that is,
   `APPROXIMATE`.

## Consequences

- One approval indexes a library for every build indexed code uses. A build nothing uses
  is approved and never a job: the queue is made of versions in use (ADR 0037).
- The admin's list shows the other builds as approved, by the same login, a moment after
  the first indexer asks for work. With no indexer running nothing is expanded, as
  nothing is indexed.
- The suffix convention is read in one place, `CrossBuild`, on the indexer's side. A
  library that names its builds another way is not expanded; its builds are approved one
  by one as before, and are not aliased.
- An alias is stated between names, with no versions: `cats-core_3` 2.12 and
  `cats-core_sjs1_3` 2.13 are joined as two versions of one package are, by `symbol_key`.
- **Invariant**: an approval is still only ever made on an admin's word. Anything new that
  inserts into `artifact_approval` has to trace back to one approval an admin made, and
  keep inside its name.

## As implemented

- The migration is `V22__artifact_builds.sql`: `artifact_approval.base_artifact_id` and
  `expanded_at`. `ingest.ArtifactIndexing` has `unexpanded`, `expand` and `otherBuilds`;
  the indexer's side is `ArtifactIndexer.expandApprovals`, before every claim.
- `scip.CrossBuild` is the one reading of an artifact id, in the module with no
  dependencies, so that the indexer still needs none of the server's.
- The panel sends `AdminUnindexedLibraries` and `AdminApprovedLibraries`, the two list
  queries with `baseArtifactId`; the ones it sent before stay registered. Its state
  still holds artifacts (`selected`, `pending`), and `State.lines` and `approvalLines`
  are what is drawn.
- **Run on Horizon's own index**, with a local api, worker and `horizon indexer` reading
  Maven Central. The admin's list showed seven `cats-effect` artifacts at 3.7.1, the
  `_3` and `_sjs1_3` builds of `cats-effect`, `-kernel` and `-std`, and `-testkit_3`.
  Approving `cats-effect_3` alone, the indexer approved 17 other builds of it, from
  `cats-effect_2.10` to `cats-effect_native0.5_3`, and none of `cats-effect-kernel` or
  `cats-effect-std`, which stayed unapproved. The two builds in use became jobs and
  releases, each holding 17 aliases. From `IO` in a browser extension source, a Scala.js
  module, go-to-definition opens `cats/effect/IO.scala` of `cats-effect_sjs1_3`, and
  from a JVM module's the same file of `cats-effect_3`; find-references gives the same
  2,062 from either, the JVM modules' and the Scala.js modules' together.
  `IOApp`'s implementations, asked under either name, are Horizon's three mains.
