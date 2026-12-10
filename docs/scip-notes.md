# What our SCIP indexer actually emits

Ground truth for Horizon's design, verified against the indexer source in
`scip-java` and against real `.scip` bytes on disk. **Several of these contradict the
upstream SCIP documentation**, because our indexer is a fork (`org.scip-code`) with
schema extensions and because it populates far fewer fields than the schema allows.

Every claim below carries a source reference. Keep them checkable — when the indexer
is upgraded, this file is the checklist.

Paths are relative to the `scip-java` checkout. The SCIP schema itself is not in that
repo; it ships in the `org.scip-code:scip-java-bindings` artifact
(`gradle/libs.versions.toml`), generated from `github.com/scip-code/scip`.

---

## 1. `index.scip` is a stream of `Index` messages, not one message

The aggregator writes a metadata-only `Index`, then **one `Index` per `Document`**,
each independently serialized and concatenated.

> `scip-aggregator/src/main/java/org/scip_code/scip_java/aggregator/ScipAggregator.java`
> (`metadataIndex()`, `processShard`), `ScipWriter.java` (`emitTyped` appends
> `index.toByteArray()`)

Protobuf repeated-field merge semantics mean the file is still parseable as a single
`Index` — and also mean it can be **streamed**: read one top-level field at a time and
handle documents incrementally.

**Design consequence.** Never `Index.parseFrom(wholeFile)`. Parse with
`CodedInputStream` so peak memory scales with the largest document, not the index.

Also: shards are processed in parallel by default, so **document order in the output is
nondeterministic**. Don't depend on it.

**Verified on real bytes.** `scip-java aggregate` over the checked-in `java/common` case
writes exactly one `Metadata` message followed by 26 `Document` messages, and a
whole-message parse of the same file yields those same 26 documents and 848 occurrences.
That is spec §8 item 4, and it is a standing test rather than a one-off measurement:
`modules/scip-index`'s `StreamLayoutTest` compares the streaming reader against
`Index.parseFrom` on a committed fixture.

## 2. `Index.external_symbols` is populated only by the Scala 3 path

The Java path (javac plugin) has no writer for it: a reference to `java/lang/String#`
from Java source carries the symbol string and **nothing else** — no kind, no display
name, no signature, no documentation.

The Scala 3 path does write it. `TastyToScip` emits an `external_symbols`-only shard
through `ScipShardWriter.writeExternalSymbols`, and `ScipAggregator` deduplicates those
and drops the ones a sibling project defines.

> `scip-tasty/src/main/scala/org/scip_code/scip_java/tasty/TastyToScip.scala`,
> `scip-shared/.../ScipShardWriter.java`, `scip-aggregator/.../ScipAggregator.java`;
> `ExternalSymbolsAggregationTest.java`

**Measured on real bytes**: zinc v2.1.0 carries 2,128 external symbols and
sbt @ 99470e1 carries 4,906. Horizon's reader keeps their relationships and nothing else
of them (ADR 0045).

**Design consequence, and the product thesis.** For Java consumers, hover and metadata
for a cross-repo target can *only* come from joining against the other repo's index.
There is no fallback metadata to degrade to, unlike Sourcegraph. This is precisely the
gap Horizon fills; it is also why an unresolved symbol can display nothing but its
parsed descriptors. For Scala 3 consumers, external symbols are a possible *degraded*
hover source for dependencies nobody has indexed — never a substitute for the join,
because they describe the classpath the consumer compiled against, not the library's
source, and carry no definition location.

## 3. There is no syntax highlighting data

`Occurrence.syntax_kind` is never written by any of the three front-ends (javac plugin,
SemanticDB, TASTy), and neither are `Document.position_encoding`,
`Occurrence.diagnostics` or `Occurrence.override_documentation`.

Aggregation no longer strips them. `ScipAggregator.rewriteDocument` used to rebuild
messages field by field. Since scip-java `d782de54` it copies each document and
occurrence from the shard (`Document.newBuilder(shard)`, `Occurrence.newBuilder(occ)`)
and rewrites only the symbol strings, so a front-end that starts emitting these fields
would get them through. That includes `Document.text` (§4).

> `scip-aggregator/src/main/java/org/scip_code/scip_java/aggregator/ScipAggregator.java`
> (`rewriteDocument`)

**Measured on real bytes**: across zinc v2.1.0 (428 documents) and
sbt @ 99470e1 (1,366 documents), no occurrence has a `syntax_kind` or `diagnostics`,
and no document has a `position_encoding`.

**Design consequence.** The API must not promise `syntaxKind`. Highlighting is the
frontend's job (tree-sitter in the browser); the backend serves raw text plus semantic
occurrences.

## 4. `Document.text` depends on the front-end

Whether a document carries its source text depends on which path indexed it:

| Front-end | Text | Switch |
| --- | --- | --- |
| javac plugin (Java) | off by default | `-Xplugin:scip … -text:on`, which `scip-java index` never passes: every build-tool integration hard-codes the plugin arguments |
| SemanticDB (Scala 2) | off by default | `-P:semanticdb:text:on`; the converter copies SemanticDB's own `text` |
| TASTy (Scala 3) | **always** | none: `TastyToScip` reads the source to index it and passes it on |

> `scip-javac/.../ScipJavacOptions.java` (`-text:on`), `ScipTaskListener.java`
> (`options.includeText ? visitor.getSource() : ""`);
> `scip-java/src/main/kotlin/.../buildtools/ScipBuildTool.kt`,
> `scip-javac/.../ScipOptionBuilder.java`, `scip-gradle-plugin/.../ScipGradlePlugin.java`
> (the hard-coded `-Xplugin:scip -sourceroot:… -targetroot:…`);
> `scip-semanticdb/.../SemanticdbToScip.java` (`doc.semanticdb.getText()`);
> `scip-tasty/.../TastyDocumentIndexer.scala` (`builder.build("scala", relativePath, text)`)

The text survives aggregation (§3).

**Measured on real bytes**:

| Index | Documents | With text | Without text | Index size | Bytes to fill | Sources zstd'd per file |
| --- | --- | --- | --- | --- | --- | --- |
| zinc v2.1.0 | 428 | 231 (Scala 3) | 161 Java, 36 Scala 2 (`compiler-bridge`, `resGenerator`) | 16.0 MB | 627 KB (+3.9%) | 0.67 MB (of 2.1 MB raw) |
| sbt @ 99470e1 | 1,366 | 1,309 (Scala 3) | 57 Java | 55.3 MB | 175 KB (+0.3%) | 1.84 MB (of 5.8 MB raw) |

Every document without text was present on disk in the checkout the index was built
from, at `project_root` + `relative_path`.

**Design consequence.** Horizon cannot rely on the indexer for text: it is partial
within one index, and an upstream indexer for another language may never emit it.
`horizon upload` fills in what is missing from the CI checkout (ADR 0014). Filling in is
cheap: the index already dominates the upload, and the stored sources are a few percent
of it.

## 5. Only two symbol roles exist in practice

`SymbolRole` defines `Definition=1, Import=2, WriteAccess=4, ReadAccess=8,
Generated=16, Test=32, ForwardDefinition=64`. Our indexer writes **only** `Definition`
(1) or `0`.

**Design consequence.** "Is this a definition" is `roles & 1`. There is no read/write
distinction, no import marking, no test tagging — so don't design API surface that
implies them.

## 6. Ranges are fork-specific typed messages

Upstream SCIP uses a packed `repeated int32 range` (field 1) holding `[sl, sc, ec]` or
`[sl, sc, el, ec]`. Our fork adds, and exclusively uses, two `oneof`s:

```proto
message SingleLineRange { int32 line = 1; int32 start_character = 2; int32 end_character = 3; }
message MultiLineRange  { int32 start_line = 1; int32 start_character = 2;
                          int32 end_line = 3; int32 end_character = 4; }

message Occurrence {
  repeated int32 range = 1;                      // never written by us
  oneof typed_range           { SingleLineRange single_line_range = 8;
                                MultiLineRange  multi_line_range  = 9; }
  oneof typed_enclosing_range { SingleLineRange single_line_enclosing_range = 10;
                                MultiLineRange  multi_line_enclosing_range  = 11; }
}
```

The packed field is never written, and both `ScipRange.from()` and
`ScipAggregator.rewriteDocument` **throw** on an untyped occurrence
(`"expected SCIP 0.9 typed occurrence range"`). `SingleLineRange` is emitted when
`startLine == endLine`, else `MultiLineRange`.

> `scip-shared/src/main/java/org/scip_code/scip_java/shared/ScipRange.java`

The schema also marks both packed fields `[deprecated = true]` — checked against
`Occurrence`'s descriptor in `org.scip-code:scip-java-bindings:0.10.0`, not inferred from
the source. So reading them takes a deliberate deprecation suppression, which is the
right shape: they are the upstream-compatibility path, not ours.

Coordinates are **0-based lines, 0-based characters, end-exclusive**.
`position_encoding` is never set, so characters are UTF-16 code units *by javac
convention only* — treat the encoding as formally unspecified and non-BMP source as a
known hazard.

**Design consequence.** The reader must handle the typed oneofs. It should *also*
handle the packed form, which costs almost nothing and makes upstream indexers
(scip-go, scip-typescript, rust-analyzer) ingestible later for free.

### Scala 3 writes backwards ranges for some right-associative calls

A range is not guaranteed to end after it starts. When a right-associative operator is
called infix, Scala 3's SemanticDB can give the operator's occurrence a single-line range
whose **end is the operator's own end and whose start is where the receiver (the right
operand) starts**, so the start comes after the end. scip-java's SemanticDB converter
copies ranges into SCIP unchanged (`SemanticdbToScip.scipRange`).

The cause is `ExtractSemanticDB.selectSpan` (scala3-compiler 3.9.0):

```scala
val end = tree.span.end                // the end of the Select: where the operator ends
val limit = tree.qualifier.span.end
if limit < end then tree.nameSpan
else Span(limit, end)                  // a right-associative receiver ends after `end`
```

First seen on scodec's `::` in a real repository's `Key.scala`, line 67 (0-based 66):
`(66, 38, 66, 37)` and `(66, 47, 66, 46)`, the same under Scala 3.9.0 and 3.10.0. Then
reproduced on a probe compiled with Scala 3.9.0 and scodec-core 2.3.3, positions checked
against the source text (0-based lines of the probe):

```
  val codec: Codec[Key] = (utf8_32 :: int32 :: vectorOfN(int32, partCodec)).as[Key]
(12, 38, 12, 37) scodec/Codec.`::`().      `::` written at 35-37
(12, 47, 12, 46) scodec/Codec.`::`(+1).    `::` written at 44-46

     val fiveSpaces: Codec[Key] = (utf8_32 :: int32 :: vectorOfN(int32, partCodec)).as[Key]
(13, 46, 13, 45) scodec/Codec.`::`().      `::` written at 43-45
(13, 55, 13, 54) scodec/Codec.`::`(+1).    `::` written at 52-54

  val longLeft = (variableSizeBytes(int32, utf8)   ::   int32)
(14, 56, 14, 53) scodec/Codec.`::`(+1).    `::` written at 51-53
```

In every case the end is exactly the operator's end, at any indentation and with any
whitespace around the operator; the start is the receiver's, not `end + 1`. Every other
occurrence on these lines is well-formed.

Not every right-associative call does it. In the same probe `List`'s `1 :: 2 :: Nil`
and `Vector`'s `0 +: v` produce **no occurrence at all** for the operator, and a
right-associative extension defined in the file being compiled (`1 ~: 2`) gets a normal
forward range. scodec's `::`, an extension in `Codec`'s companion found through the
receiver's type, is the backwards case.

Our fork's TASTy path (Scala 3, §4) cannot produce such a range: `TastyDocumentIndexer`
claims `[point, point + name.length)` only where the name is written. So these arrive
through the SemanticDB path, which fills in what TASTy did not cover.

Swapping the ends would give the whitespace between operator and receiver, not the
operator.

**Design consequence.** The reader decodes the range as the `name.length` characters
before its end, where `name` is the symbol's last descriptor, when the range is on one
line and the name is a right-associative operator (ends in `:`) that fits before the end.
Any other range that describes no text drops its occurrence (or the occurrence's enclosing
range), and is kept as a `malformed_range` snapshot warning and a `rejected_range` row. It
must not fail the document (ADR 0031).

## 7. `local N` is document-scoped

`ScipSymbols.local(int)` produces `"local " + n` (the space is load-bearing — it
disambiguates from a package literally named `local`), numbered monotonically from 0
**per `Document`**.

> `scip-shared/src/main/java/org/scip_code/scip_java/shared/LocalSymbolsCache.java`,
> `ScipSymbols.java`

SemanticDB's own form (`local8`, `local15(name)`) is translated in
`scip-semanticdb/src/main/java/org/scip_code/scip_java/semanticdb/SemanticdbSymbols.java`.

**Design consequence.** Locals must never enter a global symbol table. Key them by
`(document, symbol)` — in Horizon they live only inside the document's occurrence blob.

## 8. `scip-java maven . . …` is the unknown-package sentinel

Symbols whose owning package cannot be determined get `Package.EMPTY`, encoded as name
`.` and version `.`.

> `scip-aggregator/src/main/java/org/scip_code/scip_java/aggregator/Package.java`,
> `SymbolRewriter.java`, `PackageTable.java`

Such symbols are **repo-local and collide across repositories** — two unrelated repos
both containing `minimized/Methods#` produce the identical string.

**Design consequence.** Key on `(repo, symbol)` when the package is `. .`; on the
symbol alone otherwise. Leaf repositories make this the *common* path rather than an
edge case — see §11 — so a mistake here yields confidently wrong navigation into
another team's code, not merely a missing link.

## 9. Package coordinates: shape and attribution

The symbol grammar as realized here:

```
<symbol>      ::= <scheme> " " <manager> " " <field> " " <field> " " <descriptors>
                | "local " <id>
<field>       ::= <anything-without-a-space> | "`" <anything> "`"   -- package name / version
<descriptor>  ::= <name> "/"                  -- Package / Namespace
                | <name> "#"                  -- Type
                | <name> "."                  -- Term (field/value)
                | <name> <disambiguator> "."  -- Method; disambiguator "()" or "(+N)"
                | "(" <name> ")"              -- Parameter
                | "[" <name> "]"              -- TypeParameter
<name>        ::= <java-identifier> | "`" <anything> "`"
```

Formatting: `scip-shared/.../ScipSymbols.java` (`Descriptor.encode`, `encodeName` —
anything failing `Character.isJavaIdentifierPart` gets backticked).
Parsing: `scip-shared/.../SymbolDescriptor.java`, a **right-to-left** recursive-descent
parser returning `(descriptor, owner)`; `toplevel(symbol)` walks owners outward.
Golden cases in `SymbolDescriptorTest.java`. `_root_/` is a parser sentinel only and is
never emitted.

Real strings, from the checked-in snapshot goldens
(`scip-snapshots/expected/java/common/.../minimized/Methods.java`):

```
scip-java maven . . minimized/Methods#
scip-java maven . . minimized/Methods#`<init>`().
scip-java maven . . minimized/Methods#overload().
scip-java maven . . minimized/Methods#overload(+1).
scip-java maven jdk 17 java/lang/String#
local 0
```

and a properly-configured dependency reads:

```
scip-java maven maven/com.google.guava/guava 31.1-jre com/google/common/collect/ImmutableList#
```

Four things to internalize:

- **The manager is always literally `maven`**, including for JDK symbols
  (`maven jdk 17`). The real discriminator is the package *name*: `jdk`, versus
  `maven/<group>/<artifact>`, versus `.`.
- **The package name is slash-separated** — `maven/com.google.guava/guava`, not
  `com.google.guava:guava`. Parse it; don't pattern-match a colon.
- **The name and version fields are backtick-quoted when they contain a space.**
  `Package.scipTypedEncoding` wraps either field in backticks on seeing a space, with no
  escaping of an inner backtick (`Package.encode`). So splitting a symbol on whitespace
  is wrong twice over: a quoted coordinate field can contain a space, and so can a
  backticked *descriptor* name further right. Scan the four coordinate fields
  quote-aware, then take everything after the version as the descriptor suffix.
- **Attribution is by classfile lookup, not symbol prefix.**
  `SymbolDescriptor.toplevel` yields e.g. `com/google/common/collect/ImmutableList`,
  which is resolved to `…/ImmutableList.class` against a map built by scanning every
  dependency jar. Falling back through `jrt:/` identifies the JDK; otherwise
  `Package.EMPTY`.

Coordinates reach the aggregator through two targetroot-local files
(`scip-java/src/main/kotlin/.../buildtools/ClasspathEntry.kt`): `javacopts.txt`
(jars paired with sibling `.pom` files — doesn't work for Gradle, whose cache has no
sibling poms) or `*dependencies.txt` (TSV: `groupId ⇥ artifactId ⇥ version ⇥ path`),
written by `scip-maven-plugin`'s `DependencyWriterMojo` or `scip-gradle-plugin`'s
`WriteDependencies`.

### The classfile map is build-global, and last put wins

`PackageTable.byClassfile` is **one `HashMap` for the whole build**.
`ClasspathEntry.discoverDependenciesFromFiles` flattens every project's
`*dependencies.txt` into a single package list, and `PackageTable` puts every classfile
of every jar or directory into the map in that order. When two entries contain the
same classfile, the later one silently wins — regardless of which project the
referencing source belongs to. The order follows the directory listing of the
targetroot, so it is not even stable across machines.

> `scip-java/src/main/kotlin/.../buildtools/ClasspathEntry.kt`
> (`discoverDependenciesFromFiles`), `scip-aggregator/.../PackageTable.java`
> (`indexJarFile`, `indexDirectoryPackage`)

**Measured on real bytes**, zinc v2.1.0 as a release and sbt @ 99470e1 —
which pins `zinc 2.1.0` — as its consumer, both indexed with the local scip-java:

- Where attribution happened to be right, the join is **byte-identical**: 177 of the
  178 distinct zinc symbols sbt references match a zinc definition exactly (1,470 of
  1,471 occurrences), and all 12 sampled call sites resolved `EXACT` through Horizon's
  GraphQL to the definition range at `refs/tags/v2.1.0`.
- But sbt's `dist` project alone carries sbt **1.12.0**'s `_2.12` jars (it packages the
  launcher). Their classfiles overwrite the real ones, so 334 sbt references to
  `sbt/internal/inc/*` come out as `maven/org.scala-sbt/zinc-core_2.12 1.12.0` and
  similar instead of `zinc-core_3 2.1.0`, and 98 more as `. .`. Even Horizon's
  version-stripped fallback cannot join them: the package *name* differs.
- sbt's own definitions are hit the same way: 10,620 under `main/` are labelled
  `main_2.12 1.12.0` against 1,281 correctly labelled `main_3 2.1.0-SNAPSHOT`.
- The `xsbti` matches are right for the wrong reason. zinc's 2.10–2.13 compiler bridges
  compile against `compiler-interface 1.12.0`, so 1,460 of zinc's own `xsbti`
  definitions are labelled `1.12.0` (against 32 at `2.1.0`); sbt mislabels its
  references the same way, and the strings still agree.
- The one unmatched symbol, `xsbti/compile/ConsoleInterface1#class.`, refers to a
  `class` member nothing defines — apparently how a class literal is encoded.

**Mitigated in the indexer** (local scip-java): a contested classfile now goes
to, in order, a directory entry (a project's own output) over any jar, then the
package more projects list, then the first listed, with dependency files read in name
order (`PackageTable.Candidate.isPreferredOver`, covered by `PackageTableTest`).
Re-aggregating the same two targetroots with it:

| | before | after |
|---|---|---|
| sbt refs into zinc packages, all labelled `2.1.0` | 1,471 (`xsbti` only) | 1,834 (`xsbti` + `zinc-*_3`) |
| distinct such symbols byte-identical to a zinc def | 177 / 178 | 314 / 315 |
| sbt refs to `sbt/internal/inc/*` labelled `zinc-*_2.12 1.12.0` | 334 | 0 |
| sbt `main/` defs labelled `main_2.12 1.12.0` | 10,620 | 0 (`main_3 2.1.0-SNAPSHOT`: 11,901) |
| zinc `xsbti` defs labelled `compiler-interface 1.12.0` | 1,460 | 0 (`2.1.0`: 1,492) |
| GraphQL samples resolving `EXACT` to the zinc definition | 12 / 12 | 69 / 69 |

The 98 `. .` references to `sbt/internal/inc/*` are unchanged by the rule; where they
point has not been investigated yet.

### Attribution per project

The majority rule is still one answer for the whole build. zinc's four cross-built
compiler bridges each output the same `xsbt/*` classes from their own directory, so
under it alone all 1,182 bridge definitions came out as `compiler-bridge_2.10`, the one
that sorts first. A compatibility subproject compiled against an older library would
likewise get the majority's version, and its references would resolve `EXACT` into the
wrong release.

So the local scip-java now attributes each document against the classpath of **the
project that compiled it**, keeping the majority rule only for what that classpath does
not cover: a sibling project's output, which sbt and Gradle leave out of a project's
dependency file. Ownership comes from two places
(`scip-aggregator/.../ProjectOwners.java`, read from the targetroot by
`scip-java/.../buildtools/BuildProjects.kt`):

- **Recorded by the converter.** sbt's TASTy and SemanticDB conversion runs one project
  at a time, so `SbtBuildTool` writes each project's shards to `<key>.shards.txt`.
- **Inferred from the class directory.** A javac-written shard is owned by the project
  whose class directory (`<key>.class-dirs.txt`, reported by the sbt plugin) holds the
  classfile of a type the document defines. The plugin cannot know its project, since
  one `javac` wrapper serves every project, but it does know where the classes went.

**Shared sources.** A shard path is a function of the source path alone, so a source
several projects compile gets one document. Which project describes it is now decided on
purpose rather than by write order. Projects are converted on the build's default Scala
version first: `ThisBuild / scalaVersion`, or the version most projects use when no
project is on it. The rest follow newest Scala version first, and every later project
skips a source an earlier one wrote (`SbtBuildTool.rankProjects`, ranking in
`projects.txt`).

**Measured** by fully re-indexing the same pair: every document has an
owner. zinc has 267 recorded and 161 by class directory; sbt has 1,309 recorded and 57
by class directory; neither has any left to the majority rule. zinc's default is 3.9.0,
which no bridge is on, so the bridges' shared sources go to the newest, 2.13: 1,046
definitions labelled `compiler-bridge_2.13`. The 2.12- and 2.11-specific source
directories keep their own labels (105 and 31 definitions), and no `2.10` labels remain.
The sbt→zinc join is unchanged at 314 / 315, with 69 / 69 `EXACT`.

**What is left.** Gradle and Maven builds get attribution by class directory only: they
write no `class-dirs.txt`, so only a Gradle project's published `main` output identifies
it, and Maven lists source roots there. For those builds, test sources and unpublished
projects fall back to the majority rule. A Java source shared by cross-built projects is
attributed to the preferred project, but its document is whichever javac wrote last;
only the labels are chosen on purpose, which matters little, because Java symbols do not
depend on the Scala version.

**Design consequence.** For sbt builds, a symbol's coordinates now reflect the classpath
of the project that compiled it, and a cross-built source is described by one chosen
build of it. Horizon still cannot tell from an index which build that was.

## 10. SCIP does not intern strings

Every occurrence repeats the full qualified symbol string. Index size is dominated by
symbol text.

Measured: 47 snapshot shards total 136,460 bytes — ~2.9 KB average per source file,
max 12.9 KB — *with `text` disabled*. Extrapolating, a large monorepo's aggregated
index lands in the tens-to-hundreds of MB.

**Design consequence.** Interning symbols is the single biggest storage win available
to Horizon, both in Postgres and inside the occurrence blobs (see
[spec.md §3](spec.md#3-storage)).

**Measured against the two claims of spec §8 item 3**, over the aggregated `java/common`
index committed under `modules/scip-index`'s test resources
(`modules/occurrence-blob`'s `StorageClaimsTest` keeps these honest):

| | |
|---|---|
| Occurrences, versus distinct `(symbol, document)` pairs | 848 → 467, a **1.82×** tier-1 reduction |
| Symbol text repeated across occurrences, versus distinct per document | 34,907 → 20,079 bytes, **42.5%** of it pure repetition |
| All 26 documents' occurrence data in Horizon's blob format | 29,910 bytes framed, **11,787** after zstd |
| The largest document (149 occurrences, 13 locals) | 4,151 bytes framed, **1,470** after zstd |

Two cautions about reading those numbers. The tier-1 ratio is **weak confirmation**: these
are minimized test files where most symbols occur once or twice, and the claim in spec §3
is about a monorepo where a hot symbol has thousands of call sites — the direction holds,
the magnitude says nothing yet. And the blob figures are not purely compression: a SCIP
document also carries `SymbolInformation` for its global symbols, which Horizon stores in
Postgres instead, so some of the difference against the indexer's 14,309 bytes for that
same document (text removed) is data moved rather than data saved.

## 11. A repo's own symbols only get coordinates if the build is configured for it

`WriteDependencies` adds the project's own `MavenPublication` coordinates paired with
its `main` source set's **classes directory**, which `PackageTable.indexDirectoryPackage`
walks (gated by `--allow-exporting-global-symbols-from-directory-entries`, default on).
That is what gives a repo's *own* definitions real coordinates so other repos can link
*into* them.

A plain Gradle project **with no `maven-publish`** therefore emits
`scip-java maven . . …` for everything — exactly what the snapshot goldens show.

**An sbt build always has coordinates.** Every sbt project has an organization, a name
and a version whether or not anything is published under them, and the sbt plugin writes
them as the project's own, paired with `Compile / classDirectory`: the first line of
`<project>.dependencies.txt` in the targetroot. So the main sources of an sbt repository
that publishes nothing are not sentinel. Its test sources are: `test-classes` is paired
with no package.

> `scip-java/src/main/resources/scip-java/ScipSbtPlugin.scala` (`writeDependencies`)

**Measured**: Horizon's own build, which publishes nothing, comes out as
`maven/io.github.ghostbuster91/horizon-<module>_3 0.1.0-SNAPSHOT` in its main sources and
`. .` in its tests (1,331 documents). A project that sets no organization comes out as
`maven/default/<project name> 0.1.0-SNAPSHOT`: `default` is sbt's own word, and the name
is the directory's unless the build gives one.

**Design consequence.** Such a repo cannot be linked *into* — nobody can find
references to its symbols from elsewhere. For a **leaf** repository (a service or
application nothing depends on) that costs nothing real: navigation within the repo
works normally, and references *out* to its dependencies still carry those
dependencies' coordinates from the classpath. Horizon therefore accepts all-sentinel
uploads as a normal state and derives its onboarding list from consumption data
instead. See [spec.md §7](spec.md#7-unpublished-repositories-and-risks).

For an sbt repository the repository is not what keeps its symbols apart from another's:
the package name is. Two classes of one name in two repositories are two symbols as long
as organization or module name differ, and one symbol when both builds state the same.

## 12. Overload disambiguators are declaration-order dependent

`GlobalSymbolsCache.methodDisambiguator()` assigns `()` to the first overload, then
`(+1)`, `(+2)`… in source order, with static overloads sorted last (per the SemanticDB
spec).

> `scip-javac/src/main/java/org/scip_code/scip_java/javac/GlobalSymbolsCache.java`

Note what the symbol does *not* carry: parameter types. `Foo#bar(+1).` is a bare
ordinal, unlike a JVM descriptor (`bar(I)V`). So inserting an overload — or flipping a
method to `static`, since statics sort last — renumbers its siblings, and a symbol
string that used to mean `bar()` now means something else.

**Design consequence.** Resolve definitions against **immutable release snapshots**,
where the numbering is frozen at the version the caller compiled against; see
[spec.md §2](spec.md#2-domain-model). This removes the hazard from the main path. It
cannot be *repaired* in general, because a consumer's index records the symbol string
and no signature whatsoever (§2 above), so nothing on our side can tell two overloads
apart after the fact.

## 13. Relationships are populated and usable

- `is_implementation` for supertypes
- `is_implementation + is_reference` for method overrides
- plus, when asked for, **aggregator-synthesized inverse edges**
  (`computeInverseReferences`), giving `overridden → [overriders]`. Upstream writes them
  unless told not to (`--no-emit-inverse-relationships` on `aggregate`,
  `--aggregate-no-emit-inverse-relationships` on `index`). Our fork writes them only when
  told to, `index-artifact` and the Bazel path included, since 2026-12-10.

Excluded from the inverse pass: symbols of kind
`Class/Enum/Interface/Type/Object/PackageObject`, locals, and anything ending in
`java/lang/Object#` (which would otherwise dominate find-implementations).

> `scip-aggregator/.../ScipAggregator.java`,
> `scip-javac/.../ScipVisitor.java`

So find-implementations works. `SymbolInformation.enclosing_symbol` is populated
**only for `local N` symbols**.

**Design consequence.** An index Horizon ingests must be aggregated without the inverse
edges. One has the flags of the override it mirrors (`is_implementation` and
`is_reference`) and sits on the overridden method's own `SymbolInformation`, so nothing
tells it from an override, and Horizon stores every edge it is given. With them
`Repo#find().` lists `InMemoryRepo#find().` among what it overrides (`describe_symbol`'s
`supertypes`), and find-implementations of `InMemoryRepo#find().` answers `Repo#find().`.
Horizon never needed them: `Symbol.implementations` reads the forward edge by its target.
A snapshot ingested from an index that has them keeps them until its commit is indexed
again. The fixture `java-common.index.scip` was aggregated with them.

## 14. `SymbolInformation` fields we do get

`symbol`, `kind`, `display_name`, `documentation` (javadoc/kdoc, when present), and
`signature_documentation` — the last being a fork-specific `Signature` message
(`{language, text, occurrences}`) that is deliberately wire-compatible with `Document`
(same field numbers for `language`/`text`/`occurrences`). `Signature.occurrences` is
never set.

`SymbolInformation.Kind` has ~105 values with **sparse, non-alphabetical numbering and
aliases**. Likewise `SyntaxKind` (`Keyword`/`IdentifierKeyword` both 4;
`IdentifierNamespace`/`IdentifierModule` both 14) and `Descriptor.Suffix`
(`Namespace`/`Package` both 1).

**Design consequence.** Store the **numeric** kind value and map by number. Mapping by
enum name or ordinal position is a trap.

## 15. Pipeline shape, for ingest-side context

Two phases:

1. **Compiler plugin emits one shard per source file** at
   `<targetroot>/META-INF/scip/<relative-source-path>.scip`
   (`ScipShardPaths.SCIP_ROOT`). Each shard is an `Index` with exactly one `Document`
   and **no `Metadata`** — the absence of `project_root` is how tools tell a shard from
   a real index. Shard symbols are **bare descriptors** (`minimized/Methods#`),
   unqualified. Three front-ends write this format: `scip-javac`,
   `scip-kotlin-analysis` (K2), and `scip-semanticdb` (Scala, via SemanticDB).
2. **`scip-java aggregate` merges shards into `index.scip`**: discover shards (under
   directories and inside jars), qualify bare descriptors into full
   `scheme manager name version descriptors` strings, synthesize inverse relationships
   (a full extra read pass over every shard), and emit the message stream from §1.

Despite the name, `scip-aggregator` aggregates **per-source-file shards of one build**,
not multiple repositories. Multi-module builds are handled by passing several
`--targetroot`s to a single aggregate run — which is why Horizon models **one
aggregated index per commit**.

`Metadata` carries `version = UnspecifiedProtocolVersion` (0, so not even on the wire),
`project_root = file:///abs/path`, `text_document_encoding = UTF8`, and
`tool_info = {name: "scip-java", version: …}`. `Document.language` is written as a
**string** (`"java"`, `"kotlin"`, `"scala"`), not the `Language` enum.

## 16. Reference material

- **No index reader or query engine exists in `scip-java`.** `scip-java snapshot`
  shells out to the external `scip` CLI (`github.com/scip-code/scip`, provided by the
  nix devShell) for rendering.
- **The snapshot goldens are the best human-readable spec of the data model**:
  `scip-snapshots/expected/**` — annotated source with
  `^^^^ definition|reference <symbol>`, `kind`, `display_name`,
  `signature_documentation`, and `⌄ enclosing_range_start` / `⌃ enclosing_range_end`
  markers. Start with `minimized/Methods.java`; then `Overrides.java`,
  `Interfaces.java`, `SubClasses.java` for relationships and `Docstrings.java` for
  documentation.
- **Live shards to experiment with**, already built:
  `scip-snapshots/cases/java/common/target/gradle/scip-targetroot/META-INF/scip/**/*.scip`
  and `scip-snapshots/cases/kotlin/common/build/scip-targetroot/META-INF/scip/**/*.scip`.
  No aggregated `index.scip` is checked in.
- **Tests that pin the data model**: `SymbolDescriptorTest` (symbol grammar),
  `JdkPackageTest` (JDK version normalization), `SemanticdbSymbolsTest` (local
  translation), `KotlinAnalysisIndexerTest`.
- **Docs**: `docs/design.md` (why per-file shards; names cross-repository navigation as
  the motivation), `docs/getting-started.md` (incl. a
  "Cross-Repository Navigation (Optional)" section), `docs/manual-configuration.md`
  (authoritative on `javacopts.txt` / `dependencies.txt`). Two known errors in those
  docs: `manual-configuration.md` claims `index.scip` is JSON (it's protobuf), and
  `SymbolRewriter`'s javadoc example uses a stale symbol format.

---

## 17. scip-go

Everything above is about scip-java. This section is the same checklist for
[scip-go](https://github.com/scip-code/scip-go), read at `e44a76b` (version 0.2.10, on
`scip-code/scip/bindings/go/scip` 0.10.0, the bindings our fork's schema comes from) and
measured on real indexes of `spf13/pflag` v1.0.9 and `spf13/cobra` v1.10.2, which pins
pflag v1.0.9. Paths are relative to the scip-go checkout. What it means for Horizon is
ADR 0044.

**Layout: the same stream.** One `Index` per message written: the metadata first, then
one per document, then one per external symbol, concatenated into one file
(`cmd/scip-go/main.go`, the `writer` in `IndexCmd.Run`; `internal/index/scip.go`,
`Index`). The reader takes it as it takes scip-java's (§1).

**Symbols.** `scip-go gomod <module path> <version> <descriptors>`, formatted by the
bindings' `VerboseSymbolFormatter` (`internal/symbols/composer.go`). The first
descriptor is the package's import path as one backticked namespace, so the path's
slashes stay inside one name: ``scip-go gomod github.com/spf13/pflag v1.0.9
`github.com/spf13/pflag`/FlagSet#Parse().``. A function or a concrete type's method is a
method descriptor with an empty disambiguator, since Go has no overloading; an
interface's method is a term (`Writer#Write.`); a field, variable or constant is a term
under its type or package. Every symbol in all four indexes parsed, descriptors
included.

**Versions are git's, not a registry's** (`internal/loader/loader.go`,
`normalizePackage`; `internal/git/infer_module_version.go`):

| Whose | Version |
|---|---|
| the indexed module's own | `--module-version`, else a semver tag on `HEAD`, else any tag on it, else `HEAD`'s first 12 hex digits; `.` outside git |
| a dependency, from `go.mod` | its version, build metadata dropped (`+incompatible`) |
| a dependency on a pseudo-version | only the revision the pseudo-version ends with (12 hex digits) |
| a dependency whose version is unknown | `.`, with the module path kept |
| the standard library | name `github.com/golang/go/src`, version `go` + the consumer's `go` directive (`go1.15`), not the toolchain that compiled it |

So a tag's index and a consumer of that tag write byte-identical strings, and an
untagged head and a consumer pinned to that commit by pseudo-version do too. **Measured**:
cobra v1.10.2 references 64 distinct pflag symbols (682 occurrences), all 64
byte-identical to a pflag v1.0.9 definition. Through Horizon's ingest and
`DefinitionResolution`: 64/64 `EXACT` into the v1.0.9 release; with only pflag's head
indexed (version `45c23e5380f6`), 64/64 `APPROXIMATE` into the head. The standard library
gets 164 distinct references from cobra and nothing defines them.

A real name with version `.` is new: scip-java writes `.` for both fields or neither
(§8). Indexed outside git, every symbol of `example.com/m` carries it.

**Columns are bytes of UTF-8, and the document says so.** Every document sets
`position_encoding = UTF8CodeUnitOffsetFromLineStart` (`internal/visitors/visitor_file.go`,
`ToScipDocument`; columns from `go/token`'s byte-based `Column`). On a line with a
non-ASCII character before an occurrence, the columns are larger than UTF-16's. pflag and
cobra happen to be ASCII wherever an occurrence follows (every one of their 6,335 and
9,180 named occurrences covers its name in either unit), so the fixture
`modules/scip-index/src/test/resources/go-unicode` is a small module that is not.

**Ranges** are the typed `oneof`s (§6), written through the bindings' `AsTypedRange`;
enclosing ranges on definitions only (pflag v1.0.9: 1,098 definitions have one, no
reference does). **No `Document.text`**, as for javac (§4).

**Roles: three bits** (`visitor_file.go`, `newDefinition`, `newReference`,
`ToScipDocument`): `Definition` (1), `ReadAccess` (8) on every reference, and `Test` (32)
on every occurrence in a `_test.go` file. pflag v1.0.9: 3,549 × 1, 6,987 × 8, 2,074 × 33,
7,862 × 40. Horizon reads only bit 1 (§5), which still means "is a definition".

**`SymbolInformation`**: display name, kind, Go doc comments, and
`signature_documentation` in `go`, for globals and locals alike. Kinds seen: Package (35),
Function (17), Method (26), MethodSpecification (67, an interface's method), Struct (49),
Interface (21), Type (54), TypeAlias (55), Field (15), Variable (61), Constant (8).
`Occurrence.diagnostics` carries one `Deprecated` diagnostic on an occurrence of a
deprecated symbol; Horizon drops it with the other diagnostics (§3).

**Relationships**: `is_implementation` only, from a type to each interface it satisfies
and from its method to the interface's method (`internal/implementations`), computed with
`go/types` across the module and its dependencies. A dependency's type that satisfies one
of the module's interfaces goes to `external_symbols`; pflag and cobra have none. The
fixture `go-writers` has one: `bytes/Buffer#`, implementing the module's `Writer#`. Its
method's edge (`Buffer#Write().` to `Writer#Write.`) is computed and not emitted: the pass
collects only the types whose relationships grew, not their methods. Horizon ingests the
type's edge (ADR 0045).

**One module per run.** `project_root` is the module's root (the `go.mod` directory) and
`relative_path` is relative to it (`internal/visitors/visitors.go`,
`VisitPackageSyntax`). A module below the repository's root therefore names its files
from that directory, not the repository's. A repository with several modules needs one
run each, and under `GOPACKAGESDRIVER` (Bazel) every module is `. .` unless
`--module-path` and `--module-version` name it.
