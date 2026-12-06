# 0033: Every tracked file is uploaded, and a repository's texts are stored once per content

- **Status**: Accepted
- **Amends**: [0014](0014-source-text-from-upload.md) (decision items 2 and 4)

## Context

ADR 0014 made `horizon upload` fill in each document's text from the CI checkout, and
limited the upload to what the index names (item 2): the files the indexer indexed,
generated sources included, and nothing else. A snapshot is therefore only its indexed
sources. A README, the build definition, configuration, SQL migrations, shell scripts and
anything in a language nothing indexed cannot be opened or found by path, even though they
are files of the same commit, readable by the same people on GHE.

ADR 0014 excluded them to keep build outputs and stray local files (`.env`) out of
the upload. That concern is about what is *on disk*, not about what is tracked: a tracked
file is already on GHE, behind the same repository permissions Horizon applies (ADR 0013),
and a build output or a local secret is untracked.

Uploading every file makes 0014's storage layout (item 4) the bigger problem. Each
snapshot stores its own copy of every text under `snapshots/<id>/sources/`. Consecutive
snapshots of a repository share nearly every file, and a `release` is kept indefinitely,
so storage would grow by a copy of the whole repository per snapshot. 0014 already
named content addressing as the fix "if measurements call for it". Storing every
tracked file calls for it in advance.

## Decision

1. **The upload adds every tracked file the index does not name.** After filling in
   the index's own documents, `horizon upload` appends one `Document` per file git tracks
   at the uploaded commit that the index does not name, with `relative_path` and `text`
   and nothing else: no occurrences, symbols or language. Indexed files, generated
   sources among them, are filled from disk as before (0014 item 1). Their text has to be
   what the indexer read.
2. **Tracked files are read from git's object database at the commit, not from disk.**
   The content is then exactly the commit's, whatever the build did to the checkout.
   Nothing is followed on the filesystem, so a tracked symlink (whose blob is its target)
   and a submodule are skipped rather than resolved. Only files under the source root and
   the index's project root are added, named relative to the project root as the index's
   own paths are. Outside a git checkout, or when the commit is not in it, nothing is
   added and the CLI says so. The upload still succeeds.
3. **Only text is added.** A file is skipped when it is over 1 MiB
   (`TrackedFiles.MaxFileBytes`, far below the 64 MiB a stored text may be), when its
   first 8000 bytes hold a NUL (git's own binary test), or when it is empty. Skipped files
   are counted in the CI log, not listed.
4. **The upload protocol and the server's trust in it are unchanged.** The appended
   documents are ordinary `documents` frames. Ingest needs no new path for them, and an
   index from another tool is ingested as it was.
5. **A document with no occurrences gets no occurrence blob**, whatever the snapshot kind.
   A document without a blob is answered from its definitions, and such a document has
   none, so the blob would say nothing. Most added files are of this kind.
6. **Texts are stored once per repository and content.** The object is
   `repos/<repo_id>/sources/<git_blob_sha>/<uuid>.zst`, recorded in a `source_text` row
   (`UNIQUE (repo_id, git_blob_sha)`). Each document names its row (`source_text_id`) and,
   as before, the object's uri (`source_uri`), which is still what the API reads.
   Ingest claims the row (an upsert that also sets `last_used_at` and keeps the existing
   row's `uri`), writes the object to the claimed row's key only when the row is not yet
   `stored`, and then writes the document in its own transaction. A repository's unchanged
   file is therefore neither compressed nor written again. The generation UUID gives each
   row lifecycle a distinct object key so that deleting an old row's object cannot race
   with a concurrent re-claim of the same content.
7. **Per repository, not across repositories.** Sharing across repositories would save
   more (vendored and forked files), but whether a text is already stored would then tell
   an upload for one repository something about another's files. Per repository it never
   can, and a repository's objects are reached only through its own documents.
8. **Storage only; the upload is unchanged.** CI still sends every text. Sending only
   the ones the server lacks would need a Horizon-specific field on SCIP's `Document`, a
   pre-upload query, and an index that is no longer self-contained. Revisit it if upload
   size or time calls for it.
9. **Retention by reference.** `SnapshotGc` deletes a `source_text` row that no document
   names and that has not been claimed for `sourceTextGracePeriod`
   (`HORIZON_GC_SOURCE_TEXT_GRACE_PERIOD`, default 24 hours, never zero), and then its
   object. It works in batches, after the snapshot sweeps have dropped their documents.
   - The grace period covers the window between a claim and the document that names it.
   - The `DELETE` re-checks `last_used_at` against a row locked by a concurrent claim, so
     a row claimed during the sweep is kept.
   - The foreign key turns the remaining case, a claim older than the grace period, into
     a failed document write that the job retries, never a document pointing at nothing.
   - Rows go before objects, because the reverse order could hand a concurrent claim a
     `stored` row whose object is gone. Because each row lifecycle has its own generation
     UUID in its object key, a concurrent claim after the row is deleted creates a new
     row with a new key that the old row's delayed object delete cannot touch. The cost is
     that a failed object delete leaves an unreferenced object behind.

## Consequences

- Every file of a commit can be opened and found by path in Horizon, not only the
  compiled ones. Navigation is unchanged: the added files have none.
- Storage grows per repository with the number of *distinct* texts it has ever had in
  a retained snapshot, not with the number of snapshots. A `release` costs only the
  texts no other retained snapshot shares.
- Uploads grow by the repository's tracked text files (as uncompressed protobuf documents
  in the uploaded index), up to 1 MiB each. Every upload sends them again.
- Snapshots ingested before this change keep their per-snapshot texts under
  `snapshots/<id>/sources/`, which their prefix delete removes as before. Their documents
  have no `source_text_id`. Nothing is migrated.
- `snapshots/<id>/` now holds only occurrence blobs. Source texts live under `repos/`,
  which no prefix delete covers and only the `source_text` sweep removes.
- An index uploaded with `--no-fill-text`, or by another tool, gets neither filled text
  nor the added files, as before.
