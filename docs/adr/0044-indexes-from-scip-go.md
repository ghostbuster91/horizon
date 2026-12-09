# 0044: Indexes from scip-go

- **Status**: Accepted (decision 5, the declared tool, superseded by [0049](0049-one-snapshot-per-commit.md), which also answers the two open items about several indexers and module-rooted paths)

## Context

Horizon was built for scip-java, and spec §1 left other indexers out of scope while
keeping the reader ready for upstream's encodings. scip-go is the first one tried: real
indexes of `spf13/pflag` v1.0.9 and `spf13/cobra` v1.10.2, which pins it, went through
the reader, ingest and `DefinitionResolution` (scip-notes §17). Most of it worked as it
is. cobra's 64 distinct references into pflag are byte-identical to pflag's definitions
and resolve `EXACT` into the release, because a Go version is a git tag on both sides.

Five things did not:

1. **A module indexed outside git failed ingest.** scip-go writes `example.com/m .`, a
   real package name with no version, which scip-java never writes. Ingest records every
   named package as provided or consumed, and `package` refuses a `.` version
   (`CHECK (version <> '.')`), so the whole snapshot failed. The same `.` also made two
   repositories that indexed one module path without a version share an exact hash.
2. **Columns are bytes of UTF-8.** scip-go says so in `position_encoding`, which the
   reader ignored. Horizon stores and serves UTF-16 (the browser extension, LSP clients),
   so on a line with a non-ASCII character before an occurrence the highlight was off.
3. **A commit is a version.** An untagged module is versioned `HEAD[:12]`, and a
   dependency on a pseudo-version by the revision it ends with. `VersionOrder` read these
   as version tokens, so a revision ranked above every release when its first hex digit
   was a number and below when it was a letter.
4. **The standard library is always unprovided.** Every Go repository consumes
   `github.com/golang/go/src`, at its `go` directive's version, and nothing indexes it.
   It went to the top of the onboarding queue, as the JDK would have without V1's
   exclusion.
5. **The declared tool and the index's tool could differ.** `horizon upload` declared
   `--tool`, defaulting to `scip-java`, while the snapshot is named by the index's
   metadata. Uploading a scip-go index without `--tool scip-go` made the two disagree:
   `horizon indexed` never found the snapshot, and `SnapshotGc` could fail a running
   ingest as abandoned.

## Decision

1. **A package with a name and version `.` is scoped to its repository in `symbol_hash`
   only.** `ScipSymbol.Global.isRepoScoped` is the sentinel package (notes §8) or an
   unknown version. `symbol_key` drops the version anyway and stays global, so references
   aggregate across repositories, and a reference resolves to a real version of the
   module approximately, never exactly to another repository's unversioned copy. Such a
   symbol provides and consumes no `package`. Like a sentinel symbol, it cannot be looked
   up by its string alone (`symbol(text)`, the MCP tools), nor listed by `searchSymbols`
   as an undefined symbol.
2. **The reader converts every column to UTF-16** by `Document.position_encoding`
   (`Utf16Columns`), UTF-8 and UTF-32 alike, where the document has its text. Horizon
   still stores one unit. A document without text (the CLI could not find the file) keeps
   the indexer's columns, which are right wherever a line is ASCII up to them.
3. **`VersionOrder` does not order commit revisions or `.`.** A revision is 12 to 40
   lowercase hex digits with at least one letter. Among releases the rule is unchanged.
   A release target takes the highest release at or below it, else the newest release,
   else a revision. A revision or `.` target takes a revision, else the newest release.
   `.` candidates come last. Both approximate-candidate queries return the newest snapshot
   first, so "a revision" is the newest one.
4. **`github.com/golang/go/src` joins `jdk` outside `unprovided_package`** (V16) and
   `PackageResolver`'s query.
5. **An upload declares the tool its index names.** `horizon upload` reads the name off
   the index's metadata, and refuses a `--tool` that disagrees. `horizon indexed` runs
   before there is an index, so it keeps `--tool`, defaulting to `scip-java`. The worker
   fails a job for good when the index's tool is not the upload's (`ToolMismatch`), for
   an upload that bypassed the CLI.
6. The LSP maps scip-go's Variable (61) and MethodSpecification (67) kinds, and the
   Neovim plugin starts for `go` buffers by default.

## Consequences

- A Go repository uploads like a JVM one, with the same CLI, and cross-repository
  navigation into a module works wherever the consumer's version is a tag or a commit
  Horizon indexed.
- Columns mean UTF-16 code units for every indexer that names its unit. scip-java's
  remain UTF-16 by javac's convention only (notes §6).
- A symbol hash changed meaning for one shape of symbol, a real name with version `.`.
  scip-java never writes it, and any such symbol failed ingest before this, so no stored
  row needs rewriting.
- Anything new that hashes a symbol for a lookup by its string has to ask
  `isRepoScoped`, not `isSentinelPackage`.
- Not done, and needed for Go beyond single-module repositories at their root:
  - rebasing a module below the repository's root onto repository paths, and uploading
    several modules' indexes as one snapshot;
  - a repository with both Java and Go: a commit's snapshot is still chosen as the newest
    of its tools, so the other language's files open without navigation;
  - a dependency list read from `go.mod` (ADR 0036 sends none for Go yet);
  - indexing Go modules from a proxy, as ADR 0037 indexes Maven artifacts;
  - `external_symbols`, where scip-go puts a dependency's type that implements one of the
    module's interfaces.
