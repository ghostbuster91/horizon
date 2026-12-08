# Test fixtures

The two scip-java files are **unmodified indexer output**, byte for byte. Nothing here was
hand-written or re-encoded, which is the point: the reader's job is to accept what
scip-java actually emits, and a fixture we built ourselves could only prove that the
reader agrees with our own idea of the format.

Produced from [scip-java](https://github.com/scip-code/scip-java) at commit
`65134ea` (2026-11-20), Apache-2.0, from its checked-in snapshot cases.

| File | What it is |
|---|---|
| `java-common.index.scip` | An aggregated index: metadata-only `Index` followed by 26 per-document `Index` messages (notes §1) |
| `Methods.java.shard.scip` | One per-source-file shard — an `Index` with a single `Document` and **no `Metadata`** (notes §15) |
| `go-unicode.index.scip` | scip-go's index of `go-unicode/` (notes §17): one Go file whose names, strings and comments are not ASCII, indexed outside git so that its module's version is `.` |
| `go-writers.index.scip` | scip-go's index of `go-writers/` (notes §17), versioned `v0.1.0`: an interface the standard library's `bytes.Buffer` implements, which scip-go records as an external symbol (ADR 0045) |

## Regenerating

```sh
cd <scip-java checkout>
./gradlew :scip-java:installDist          # if build/install is absent
scip-java aggregate \
  --targetroot=scip-snapshots/cases/java/common/target/gradle/scip-targetroot \
  --output=java-common.index.scip
```

The shard is a straight copy of
`scip-snapshots/cases/java/common/target/gradle/scip-targetroot/META-INF/scip/**/minimized/Methods.java.scip`.

Regenerating will change the fixtures in ways the tests pin deliberately — document
count, occurrence totals, `tool_info.version`, and the absolute `project_root` of the
machine that ran the aggregator. That is intended: these are the numbers that say
"the format still looks like what §1–§15 of the notes describe", so a diff here is a
prompt to re-read the notes, not noise to paper over.

## What this data is, and what it is not

The `java/common` case has **no `maven-publish`**, so every symbol it defines carries
the `. .` unknown-package sentinel (notes §8, §11) — the leaf-repository shape that
spec §7 says is the common case. References out to the JDK carry real coordinates
(`scip-java maven jdk 21 java/lang/String#`). What these fixtures therefore cannot
exercise is a symbol with real `maven/<group>/<artifact>` coordinates; the exact
cross-repo join of spec §8.1 is covered in `modules/scip` against symbol strings, and
end to end it needs two indexed repositories, which is an ingest-level test.

These documents also carry `Document.text`, because the snapshot harness builds with
`includeText`. That is *not* the default for javac (notes §4), but it makes the fixture
its own oracle for `ScipTextFillSuite`: strip the text, fill it back, and the result
must be the fixture byte for byte (ADR 0014).

## The scip-go fixtures

`go-unicode/` and `go-writers/` hold each module's own files. scip-go writes no
`Document.text`, so the tests fill it from them, as `horizon upload` does from a checkout.
In `go-unicode` they are also the oracle: its columns are bytes of UTF-8, and each
occurrence must cover its name once the reader has converted them to UTF-16 by that text.

Produced by scip-go 0.2.10 (`scip-code/scip-go` at `e44a76b`, Apache-2.0), built with Go
1.26, each run in a copy of its directory outside any git repository:

```sh
scip-go index -o go-unicode.scip                                # in go-unicode/
scip-go index -q --module-version v0.1.0 -o go-writers.scip     # in go-writers/
```

One field of each was then rewritten: the metadata message's `project_root`, from the
absolute path of the machine that ran it to `file:///build/go-unicode` or
`file:///build/go-writers`. That message is the file's first frame, re-encoded with only
that field changed; every frame after it is scip-go's bytes, unchanged.
