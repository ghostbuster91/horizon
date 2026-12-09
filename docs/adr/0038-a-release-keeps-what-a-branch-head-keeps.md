# 0038: A release keeps its occurrences and postings

- **Status**: Accepted (its one exception, a release recording no `package_consumed_by`, ended by [0050](0050-a-snapshot-can-be-a-head-and-a-release.md))
- **Amends**: [0001](0001-postgres-and-s3-tiered-storage.md), the `release` storage
  profile; [0027](0027-references-from-default-branch-heads.md), with which snapshot a
  Maven artifact is counted by

## Context

A `release` snapshot kept definitions only (spec §3): "nobody browses files at `v1.2.3`",
and dropping the bulk made a release cheap to keep. ADR 0014 already gave it its files'
text, because an exact jump lands in one.

That jump is the common case, and it was a dead end. A reference in a service resolves
into the library's file at the version it was built against, the file opens, and nothing
in it leads anywhere: its occurrences were never stored, so a call two lines down has no
definition, and `occurrences` lists the file's own definitions and nothing else. With
libraries indexed from what they published (ADR 0037) every one of them is a release, and
so is every dead end.

The calls a library makes to itself were missing for the same reason. "Who calls this"
answered with the callers in our repositories and none of the library's own.

## Decision

1. **A release is ingested as a branch head is**: definitions, the occurrence blob of
   every document, and the postings (`symbol_document`). So inside a release file
   `definition`, `hover`, `references` and `implementations` answer from any position, not
   only from a definition's.
2. **Except `package_consumed_by`**, which a release still does not record. A release's
   dependencies would be pinned by it for as long as it is kept
   (`droppable_release_snapshot`), and would appear in `unprovided_package`, where with
   ADR 0037 each would wait to be indexed in its turn.
3. **Retention is unchanged.** A release is dropped when no `ready` snapshot consumes a
   package it provides (ADR 0005), and its blobs and postings go with it as its
   definitions and text did.
4. **Across repositories, a Maven artifact is counted by the release indexed last.** ADR
   0027 counts a repository by the head of its default branch, because every other
   snapshot of it repeats most of the same call sites. An artifact has no branch, and its
   versions repeat each other the same way, so one stands for it. A GHE repository's own
   releases are still never what it is counted by: its default branch has the same calls.
   `REPOSITORY` and `DOCUMENT` scope read the snapshot asked in, release or not.
5. **`Document.definitionsOnly`** says whether only a file's definitions are known. It is
   true for a document of a release ingested before this, which has no blob and answers as
   it did. `symbols_at` reports it from the document (`McpDocumentOccurrences`), no longer
   from the snapshot's kind.

## Consequences

- Navigation continues from wherever a jump into a library landed, and find-references on
  a library's symbol includes the library's own uses of it.
- A release costs what a branch head does: a blob per file in object storage and a posting
  per symbol and file in Postgres. Each lasts only as long as something indexed depends on
  that version.
- Releases ingested earlier stay as they were until they are uploaded again.
- Which version of an artifact is counted is the one indexed last, not the highest:
  indexing an older version after a newer one changes which calls are shown. Comparing
  versions in SQL is what choosing the highest would take.
- Anything new that adds up postings across repositories takes one snapshot per
  repository by the same rule (`SymbolReferencesDataSource`'s `DefaultBranchHead`).
