# 0037: A library from a Maven repository is indexed from what it published

- **Status**: Accepted (item 14, how an artifact is indexed, superseded by
  [0043](0043-artifacts-indexed-by-scip-java-index-artifact.md))
- **Amends**: [0018](0018-repository-visibility-from-ghe.md) and
  [0023](0023-a-repository-is-ghes-id-not-its-name.md), for one kind of repository GHE
  knows nothing about; [0007](0007-auth-and-acl-model.md), with an admin and a second scope
  of upload token; [0020](0020-upload-credentials-read-job-progress-only.md), with what an
  indexer's token may ask for

## Context

A jump from indexed code into a library ends where Horizon's index ends. For a library
whose repository uploads, that is nowhere; for one it does not have, a third-party library
or the many of our own that are not indexed yet, the symbol resolves to nothing. `symbol`
rows for them exist, named by their callers (`searchSymbols` finds them, AGENTS.md), and
`unprovided_package` (spec §7) lists them by how many repositories use each. Nothing turns
that list into indexes.

A published artifact can be indexed without its repository or its build. Checked on real
artifacts with scip-java as it is:

- **Java**: the sources jar is compiled by `javac` with scip-java's plugin (its manual
  build, `--build-tool=SCIP`), against the dependencies Coursier resolves from the POM. No
  Maven, no Gradle, no clone. `junit:junit:4.13.2` gave 219 documents and 2,236
  definitions, every one under `maven/junit/junit 4.13.2`.
- **Scala 3**: the binary jar carries TASTy, which scip-java reads without compiling
  anything. `com.monovore:decline_3:2.6.2` gave 17 documents and 1,096 definitions, all
  under `maven/com.monovore/decline_3 2.6.2`, with source text.
- **Scala 2** has no TASTy and is not compiled, and the **JDK** is not a Maven artifact.
  Neither is covered here.

Three things had to be decided: what such a library is in a model where every repository
is GHE's, who says which libraries are fetched, and where the indexing runs.

## Decision

### An artifact is a repository GHE does not know

1. **A Maven artifact is a `repo` row named `maven:<groupId>/<artifactId>`**: `ghe_org` is
   `maven:` and the group id, `ghe_name` the artifact id. GHE allows no colon in an owner's
   name and `createIndexUpload` refuses one, so no GHE repository can have such a name and
   no upload GHE vouches for can land on such a row. `repo_maven_has_no_ghe_id` keeps the
   row without a GHE id whatever happens.
2. **Each version is a `release` snapshot of it**, with ref `refs/tags/<version>`. So
   `repository(owner: "maven:com.google.guava", name: "guava")` and its snapshots read
   like any other, `revision: "33.0.0-jre"` names one, and a version is dropped by the
   existing release GC when nothing indexed depends on it any more (ADR 0005).
3. **Its commit is the SHA-256 of the version and the jars that were indexed**: a
   published artifact has no commit. Hashing the version together with both jars yields 64
   hex characters that stay identical when the same version is indexed again (so re-indexing
   replaces its snapshot) while preventing two versions with identical sources jars from
   colliding on `(repo_id, commit_sha, tool_name)`.
4. **It is `internal`**: every signed-in person reads it, nobody else does. Not `public`:
   what the indexer fetches is whatever the repositories it is given serve (item 9).
   Fixed, not GHE's answer (ADR 0018), because there is no repository for GHE to describe.
   It has no default branch.

### An admin approves artifacts, not versions

5. **An admin is a signed-in person whose GHE login `HORIZON_ADMIN_LOGINS` names**
   (comma-separated). Nobody is one unless it is set. It is the first thing in the API only
   some people may do, and a list in configuration is all it needs.
6. **`unindexedArtifacts(query, first)`** is the admin's list: every version of a Maven
   library that a `ready` snapshot uses and none provides, grouped by artifact, the most
   used first, with where each stands (`NOT_APPROVED`, `QUEUED`, `INDEXING`, `INGESTING`,
   `FAILED`, `UNSUPPORTED`) and why a failed one failed. It is `unprovided_package`
   **across all repositories**, private ones included: the admin sees which libraries a
   repository they cannot read uses, and nothing else about it. `approvedArtifacts` lists
   the approvals.
7. **`approveArtifact(groupId, artifactId)` is a standing approval** (`artifact_approval`):
   every version indexed code uses now, and every version it moves to later. Approving a
   version at a time would put an admin behind every dependency bump. `revokeArtifactApproval`
   withdraws it and what is still waiting; what is indexed stays. `retryArtifactIndex` puts
   a version that ended back in the queue.
8. **Nobody files a job.** A job (`artifact_index_job`, keyed by the `package` row) is made
   for every unprovided version of an approved artifact when an indexer asks for work. So
   a version code moves to next month needs nobody, and a version provided since (its
   repository started uploading) is dropped from the queue the same way.

### The indexer is a role that talks to the API

9. **`horizon indexer` fetches from the Maven repositories it is given, and from no
   others**: Maven Central unless `--repository` says otherwise. Not Coursier's defaults,
   which read `COURSIER_REPOSITORIES` and the local Ivy repository. `unprovided_package`
   also lists our own libraries whose repositories are not indexed yet; an indexer that
   could fetch those from an internal repository would publish a private repository's
   source to every signed-in person on one approval. Pointing it at such a repository is
   therefore a flag someone has to write. A library the repositories do not have is
   `UNSUPPORTED`, with a message saying to index its repository instead.
10. **It holds no database and no object-store credentials.** It needs a JDK, scip-java
    and a network path to the Maven repositories, which the server image has none of, so
    it runs elsewhere and reaches Horizon as an uploader does: over the API, with a token.
11. **Its token is an upload token of scope `artifacts`**
    (`horizon token issue --artifacts`), bound to no repository. Neither scope passes for
    the other: a repository's token cannot claim, and an indexer's uploads for no
    repository.
12. **It claims, uploads under the claim, or says why not**, with four fields a bearer may
    call beside the ingest ones:
    - `claimArtifactIndex` gives the oldest job, or `null`. The claim is a lease
      (`ArtifactResolver.Lease`, 30 minutes): after it, the job is anyone's, and the
      indexer that lost it can neither upload nor report. A job claimed three times
      without an answer is given up on.
    - `createArtifactIndexUpload(claimId, commitSha, sizeBytes, toolName)` returns a
      presigned PUT, as `createIndexUpload` does. **The repository, ref and kind come from
      the claim**, so the token can put nothing anywhere but where its job says.
    - `finalizeArtifactIndexUpload(claimId)` hands the upload to the ingest queue. From
      there it is an upload like any other; ingest is unchanged.
    - `failArtifactIndex(claimId, outcome, detail)`: `RETRY` for what may pass (the
      network), `FAILED` for what was tried and did not index, `UNSUPPORTED` for what there
      is nothing to index from.
    `finalizeIndexUpload` refuses an artifact's upload to everyone.
13. **A version is indexed again only when its snapshot was collected.** The release GC
    drops an indexed version nothing depends on. If code goes back to it, the job starts
    over: its ingest job outlives the snapshot with a null in its place. A version whose
    snapshot is there and still does not provide its package is `FAILED` ("nothing in it is
    defined under these coordinates") and is not indexed in a loop.

### How an artifact is indexed

14. **TASTy if the binary jar has any, `javac` otherwise** (`ArtifactSources.plan`).
    - *Java, and Kotlin beside it.* The sources jar is unpacked and compiled with
      `-proc:none`: an annotation processor is the library's own build's business, and
      running one would be running code from the jar. The artifact's own binary jar is on
      the classpath. Nothing is read from it; scip-java names a symbol's package by the jar
      its class is found in, and that is what gives the definitions their coordinates.
      Files that fail to compile cost those files, as scip-java already allows.
    - *Scala 3.* scip-java's TASTy reader is run on the binary jar. It wants each source
      where the library's build had it (`core/src/main/scala/cats/Functor.scala`), and a
      sources jar keeps them by package, so it is run twice: once to learn the paths it
      asks for, then with each file put at the longest tail of its path the jar has. The
      coordinates come from a `dependencies.txt` written from what Coursier resolved.
15. **A release records no dependencies of its own**, as before (spec §3). Otherwise every
    library an indexed library uses would appear on the admin's list in its turn.

## Consequences

- A jump into an approved library resolves exactly, at the version the caller was built
  against, and the library's file opens. With ADR 0038 navigation goes on from there.
- Jars from outside are unpacked and compiled on the indexer's machine. Unpacking writes
  only under its own directory and caps what it writes; `javac` runs no processor; nothing
  from the jar is executed. The indexer still should not run where a compiler bug is
  expensive.
- Kotlin top-level functions come out without coordinates (scip-java looks for a class
  file named after them). They are indexed, and nothing outside the artifact links to them.
- The Scala 3 path depends on the wording of a warning scip-java prints for a source it
  cannot find, and on finding its jars next to its launcher. Both would be better as an
  option of scip-java itself: an entry point that takes a binary jar, a sources jar and
  the dependencies.
- Two artifacts whose coordinates differ only in case would share a row
  (`repo_ghe_identity` is case-insensitive). None is known.
- The lease is not renewed. An artifact that takes longer than 30 minutes to index is
  taken again by the next indexer; both upload, and the second replaces the first.
- Anything new that lets a credential upload must say which repositories it reaches, as
  item 12 does, and anything new that reads `repo` as "a GHE repository" has to allow for
  a row GHE has no id for and never will.
