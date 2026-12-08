# 0046: A document records whether git tracks its file, as `horizon upload` sees it

- **Status**: Accepted

## Context

An index names the files the compiler read, and some of those the build wrote: sources
generated under `target/` or `build/` (Smithy4s, protobuf, sbt-buildinfo, annotation
processors). `horizon upload` fills in their text from the CI checkout like any other
indexed file (ADR 0014), so they are documents with text and occurrences. An editor opens
them through `horizon:` URIs, and navigation into them works.

A web client cannot do the same. The browser extension (ADR 0035) turns every location into
the code host's page for that file at that commit, and the code host has no page for a file
git does not track: a jump into generated code lands on a 404. Linking anywhere else first
needs to know which locations those are, and nothing recorded says. Ingest has no git: it
sees a path and a text, and a generated file looks like any other.

Only the checkout knows. `horizon upload` already reads the commit's tree to add the
tracked files the index does not name (ADR 0033), so it can as cheaply say which files the
index does name that are not in that tree.

What the code host is (GHE today, others for libraries later) is a separate fact, of the
repository, and is not decided here. Whether a file is in the commit's tree holds for any
host: a generated file is missing from all of them.

## Decision

**`horizon upload` sends the indexed paths git does not track at the commit as
`createIndexUpload(input: { untrackedPaths })`. Ingest records `document.tracked` from it,
and `Document.tracked` exposes it.**

1. **The CLI asks git's tree, not the disk** (`TrackedFiles.untracked`). An indexed path is
   tracked if the commit's tree has a regular or executable file at it, after the same
   normalization `document.relative_path` gets. A tracked symlink or a submodule's file
   is not a file of the commit, and no code host shows its content at that path, so it
   counts as untracked. Only names are read, in a second walk of the tree after the fill.
2. **Not known is not "none".** `untrackedPaths` is omitted, and every document's
   `tracked` is null, when the CLI could not ask: an older CLI, `--no-fill-text`, a source
   root outside a git checkout or without the commit, an upload that bypassed the CLI, an
   artifact indexed from a sources jar (ADR 0043). An empty list says every indexed file
   is tracked. Documents from before this ADR are null too.
3. **Staged on the upload row, as `index_upload.untracked_paths text[]`**, written with
   the row, read by the worker apart from the row (finalize loads the row too, and has no
   use for the list), and set back to null by `SnapshotGc` once the job is `ready` or
   `failed` or the upload is abandoned, as ADR 0036's lists are dropped. An array, not a
   table like `index_upload_dependency`: it is only ever read whole, by one job.
4. **A document is tracked unless the list names it.** A file `horizon upload` added
   because the index did not name it came from the tree, so it is tracked whenever the
   list is known. The API bounds the list (`MaxUntrackedPaths`) and refuses an empty,
   overlong or control-character path.
5. **`Document.tracked: Boolean`**, null when not known. A client that turns a location
   into a code host's URL asks it; how such links are modelled is a later decision.

## Consequences

- A client can tell a generated file from a committed one, and route the first to a page
  of Horizon's own instead of a 404. Until a client does, nothing behaves differently.
- **A newer CLI sends `untrackedPaths` on nearly every upload**, unlike `dependencies`,
  which only builds with dependency files send. So a CLI with this needs a server with it:
  upgrade the server first. An older server refuses the argument and the upload fails.
- A file the build wrote over a tracked one is tracked: the code host's page shows the
  committed version while Horizon shows the generated one. This is the same gap ADR 0033
  accepts for the text of files the index does not name, the other way round.
- Anything new that writes `document` rows has to say what it knows about `tracked`, and
  write null when it knows nothing.

## Note: SCIP's own proposal for build-generated documents

Added 2026-12-08; the decision above is unchanged.

[scip-code/scip#537](https://github.com/scip-code/scip/issues/537) ("SEP: Indexing of
documents generated at build-time", open since 2026-12-01) is the same problem from the
indexer's side. As last proposed there, an index would name a `Metadata.build_root` and
carry the documents under it in a new `Index.build_documents` field, with paths relative
to that root. A maintainer would rather have a flag on ordinary documents. Nothing is
merged.

- **It is about out-of-tree builds**, where a generated file is outside `project_root`.
  Output inside the checkout (`target/`, `build/`) stays in `documents`, so git is still
  the only thing that knows about those, and this ADR is still needed.
- **Horizon has the gap it describes.** A document outside the checkout has no path
  relative to it, so `horizon upload` cannot fill its text.
- **If it is merged and scip-java adopts it**, Horizon needs:
  - `ScipIndexReader` to read the new field. It walks the top-level fields by hand and
    skips one it does not know, so those documents would leave ingest without an error;
  - a way to keep a build document apart from a source document at the same relative
    path, which the proposal's own example has;
  - the text of a build document, filled from the build root;
  - `tracked = false` for a build document from the index itself, with git deciding for
    the rest.
