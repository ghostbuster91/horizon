# 0051: A repository says which package names are one package

- **Status**: Accepted; the items under "To check before accepting" are still open, but
  for the sibling rule, which was run on Horizon's own build (see "As implemented"). It
  is how [0048](0048-generated-code-implements-its-schema.md) joins a shape that several
  artifacts carry. It widens spec §2 step 4, adds a step before it, and widens what
  `Symbol.references` and `Symbol.implementations` join on.

## Context

A symbol is joined across repositories by its string. `symbol_hash` is the whole string,
and `symbol_key` is the package name and the descriptors, without the version (spec §2).
A consumer writes the package name of the jar it compiled against. So the same code under
two package names is two symbols, and nothing joins them:

- **A cross-built library.** `foo_3`, `foo_2.13`, `foo_sjs1_3` and `foo_native0.5_3` are
  built from mostly the same sources. The library's index is built once, for one of
  them. A consumer on another Scala version or platform points at a name nothing
  defines, and its references are not counted with the others'.
- **A cross-platform build indexed as a whole.** scip-java names a class by the project
  whose class directory holds it, from one map for the build where the last entry wins
  (notes §9). A class of the shared sources gets whichever platform's name came last,
  and that order is not stable.
- **A model registry** (ADR 0048). It publishes a jar for each namespace, bundles
  that copy shapes out of many namespaces, and a jar of the whole model. A consumer
  generates code from its bundle, so one shape has a name for each bundle it is in.

The version is already treated this way. A key has no version in it, so two versions of
a library aggregate, an exact definition is found when that version is indexed, and
otherwise the nearest version answers and says it is approximate. A cross-build's suffix
is another axis of the same thing: one API, built another way.

### Options considered

1. **One name, declared by the producer** (ADR 0048's A). The consumer's indexer
   reads a declaration out of the jar and writes the producer's name. Nothing changes in
   Horizon. It needs an indexer that reads declarations, which scip-java is not, and a
   producer that can change its jars. Not excluded by this ADR.
2. **An alias for each symbol** (ADR 0048's B), as a SCIP relationship (`is_definition`)
   from each copy to the symbol defined. To know which symbols two variants share, a
   build has to compile both, and then it has both definitions anyway. The index grows by a
   `SymbolInformation`, and `symbol` by a row, for every symbol of every variant.
3. **One name written at ingest**: keys computed under a canonical package name. An
   alias learnt after a snapshot was ingested would need its postings re-keyed, and
   removing one could not be undone.
4. **An alias for each package, read at query time.** Chosen.

## Decision

1. **An alias is a pair of package names, held by a snapshot.** It says that the two
   names are builds or copies of one package. It has no version and no direction (a
   copy, decision 8, adds versions). A snapshot gets one in two ways: its upload states
   it, or its index shows it (decision 2). Both are rows of `snapshot_package_alias
   (snapshot_id, name_a, name_b, inferred)`, and nothing reads the two differently.
   - A stated alias travels with the upload, as the dependency list does (ADR 0036):
     `createIndexUpload` takes `packageAliases`, staged on the upload and recorded by
     ingest.
   - `horizon upload` reads them from `*.aliases.txt` files, two package names to a
     line (four fields for a copy), in the directories it already reads
     `*dependencies.txt` from, and from `--aliases <file>`. Whatever indexed the
     repository writes the file: it knows the build.
   - **For an sbt build our scip-java fork's plugin writes it**, into the targetroot,
     beside the `*.dependencies.txt` it writes for each project. It already reads what
     the file needs, from settings, without compiling anything:
     - the project's own artifact name (`CrossVersion` applied to `projectID`), and the
       same for each version in `crossScalaVersions`;
     - the Scala.js and Scala Native projects of the build, which it leaves out of the
       index: one with the project's organization and module name is its other
       platform.
   - The sentinel package cannot be named in one.

2. **Ingest infers an alias from a document that defines one thing under two package
   names.** Two definition occurrences in one document, with the same range, whose
   symbols have the same scheme and descriptors and different package names, make
   those two names an alias of the snapshot.
   - That is what a library indexed in two of its builds looks like: the sources they
     share are one document (ADR 0049), and each definition in it has a symbol for
     each build. Such a repository needs no file.
   - The rule asks for the same descriptors because one range often defines several
     things: a case class and its companion, a field and its accessor. Those differ in
     their descriptors and share a package, so they infer nothing.
   - Neither `local` symbols nor the sentinel package infer one. The versions are not
     compared.
   - One shared file is enough to alias two packages whole. Two modules that compile
     one source file into two artifacts are aliases from then on, for every symbol
     the two spell alike.

3. **An alias counts while the snapshot that holds it is one resolution reads, and
   provides one of the two names.**
   - Resolution reads a repository's `ready` default-branch head and its releases (spec
     §2 step 3). An alias is in force exactly as long as such a snapshot holds it.
     Nothing is stored about a package beyond that, so a wrong alias is corrected by the
     next upload.
   - Providing one of the names keeps an alias with the code it is about. It is not a
     guard: an index can already define symbols under any package name.

4. **A symbol's names are its own package and the packages aliased to it.** The same
   scheme and descriptors under each of those names are computed when a query runs.
   No `symbol` row and no posting is written for an alias, and nothing is re-keyed.
   An alias is not followed twice: the names are the pairs that name this package, not
   the pairs of those.

5. **`Symbol.definition` falls back through the alias, and says approximate.** After the
   local and the exact step, and a copy's (decision 8), step 4's candidates are the
   definitions under any of the symbol's names. They are ranked by version as before
   (`VersionOrder`), and among equal versions the symbol's own package comes first.
   - The answer through an alias is `APPROXIMATE`, as another version's is. It says
     "this build is not indexed, and here is the same symbol in another".
   - A symbol only one build has (a class under `scala-3/`) resolves when that build is
     indexed and not otherwise, as a symbol only one version has.

6. **`Symbol.references` and `Symbol.implementations` join every name.**
   - References add up the postings of the symbol's own key and of the same descriptors
     under each aliased name. Where one of those names defines the symbol, the names
     aliased to that one are added too. That is how a consumer of one bundle sees the
     consumers of another: through the namespace's package, which defines the shape.
   - The implementations walk expands every key it takes the same way.
   - Scopes, the default-branch rule (ADR 0027) and the ACL predicate (ADR 0013) apply
     to each key as they do to one.

7. **A build that needs one variant exactly indexes that variant.** The exact step then
   finds its definitions, and the alias is left to join references and to answer for
   the variants that are not indexed. Two variants' indexes go up together: ADR 0049
   writes the sources they share as one document.

8. **A copy is stated with its versions, and answers exactly.** A package that carries
   another's code unchanged, as a registry's bundle carries a namespace's shapes, is
   stated in four fields: this package at this version carries that package at that
   version.
   - It is an alias in everything above: its two names join references and
     implementations, and stand in step 4.
   - **`Symbol.definition` tries it after the exact step.** For a symbol of a package at
     a version, it takes the same scheme and descriptors under each package and version
     that one is stated to carry, and looks them up as the exact step does, by hash.
     The answer is `EXACT`: the producer says it is the same code at that version.
   - **It is kept for the repository, not for the snapshot.** A published version does
     not change, so what it carries is a fact that outlives the commit that said it:
     `package_copy (repo_id, name_a, version_a, name_b, version_b)`. A later statement
     for the same package, version and carried package replaces it. It counts while the
     repository has a snapshot resolution reads that provides the carried package.
   - **Only an upload of the default branch or of a release writes one.** A pull
     request's or another branch's would outlast the snapshot it came with.
   - **A file states what its commit's build publishes, and nothing sends a copy apart
     from an upload.** A version published before its repository stated copies has
     none. Its consumers are answered through the alias, approximately.
   - A copy is never inferred, and a cross-build is not one: two builds of a library
     can differ.

   So a consumer of an older bundle is answered exactly as long as the namespace
   version that bundle carries is still indexed: by the default branch's head while the
   namespace has not been published again, and by a release after that (ADR 0050).

9. **Retention and the admin's list read through a copy and an alias.** A consumer
   names the package of the jar it compiled against, and the snapshot that answers it
   provides another. `package_consumed_by` and `package_provided_by` then never meet.
   - `droppable_release_snapshot` (ADR 0005, 0050) counts a head that consumes a
     package at a version as consuming what that version is stated to carry, and the
     same version of each package aliased to it. Without this a registry's releases
     have no consumer, and each is retired at its first check.
   - The admin's list of unindexed artifacts (ADR 0037) leaves out a package some
     repository states a copy for. Its code is that repository's and is never indexed
     from its jar. A package that only has an alias stays on the list: indexing that
     build from its jar is how it gets exact answers.

## Consequences

- **What gets easier**
  - A consumer on another Scala version or platform than the library's index gets
    go-to-definition, and is counted among the library's references.
  - A library indexed in every build gets exact definitions for each, and its
    references joined, with no file: the index is the evidence.
  - A shape that a registry publishes in many jars is one shape for references and
    implementations, with nothing new in a jar and no change to a consumer's indexer.
    The registry indexes its model files once and sends the map of what each jar
    carries.
  - A copy lands exactly, on the version the consumer's jar carries.
  - Jars already published work for references and implementations, since an alias
    names the package and not a version.
  - Adding or removing an alias takes effect with the upload. No migration, no re-keying.
- **What gets harder**
  - **An alias is coarser than the truth.** Two variants can hold different classes
    under one name, and their references are then added up as one. A method's overload
    number comes from declaration order (notes §12), so if two compilers number them
    differently the alias lands on another overload.
  - **A copy is only as exact as what is indexed.** The row says which version of the
    namespace to look for. If no snapshot that resolution reads defines that version,
    the answer falls back to step 4 and says approximate.
  - **A version published before its repository stated copies never lands exactly.**
    Its copies are not stated afterwards. A consumer pinned to one gets the newest
    definition at or below its version, labelled approximate, until it moves to a
    version published since.
  - **Copy rows are never collected**, as `symbol` and `package` rows are not. A bundle
    published again adds a row for every package it carries.
  - **A wrong copy stays until it is stated again.** Leaving the line out does not
    remove it.
  - **Version order has to mean something across the names.** Ranking compares the
    consumer's version with the versions of an aliased package. A cross-build shares its
    versions. A registry's bundles and namespaces do, being tags of one line. A
    producer whose artifacts are versioned apart gets an arbitrary pick among releases.
  - **A query takes as many keys as the package has names.** A registry's namespace is
    aliased to every bundle that carries it, and a bundle to every namespace in it. A
    file view resolves definitions for all its symbols at once, each under every name.
  - **Three queries change**: step 4 in `DefinitionResolution` and
    `DefinitionDataSource`, the references sums, and the implementations walk.
  - **A library indexed in one build needs the file, and somebody has to write it.** For
    sbt that is a change to our scip-java fork's plugin, and until it is made such a
    library has no aliases. Maven and Gradle builds have no such plugin of ours.
  - **A library that wants none has to index every build**: compile each Scala version
    and platform in CI and upload their indexes together. The fork leaves Scala.js and
    Scala Native out today.
  - **An inferred alias cannot be taken back by leaving a line out of a file.** It is
    there as long as the snapshot's documents show it.
  - **Two more views read aliases**, the retention view on every pass of `SnapshotGc`.
- **Invariants**
  - Go-to-definition is exact for the symbol's own string, or through a copy stated
    with both versions. Nothing reached through an alias without versions is exact.
  - An alias joins at query time. Nothing stored is keyed by one.
  - An alias lasts as long as a snapshot that holds it is read. A copy lasts as long
    as its repository.
  - Anything new that adds up postings or walks relationships by key takes the symbol's
    names, not its one key.
  - Anything new that asks who consumes a package asks through copies and aliases.

## Not decided here

- **Collecting copy rows.** One is of use only while some snapshot consumes that
  package at that version, but a version is published before it is used, so the rule
  would need a grace period of its own.

## To check before accepting

- Whether Scala 2 and Scala 3 number overloads alike in scip-java.
- The inference on a real index of two builds: that the shared definitions do come out
  with one range and the same descriptors, and how many packages a build's shared
  source directories alias that are not builds of one library.
- The sibling rule on a real cross-platform build. Measured on Horizon's own: the fork
  indexes `apiQueriesJVM` only, the shared sources are named under
  `horizon-api-queries_3`, and nothing in the index names `_sjs1_3`. Its 97,658
  relationships are `is_implementation`, `is_reference` or both, and none is
  `is_definition`.
- The registry's numbers: how many aliases one snapshot states, how many names a
  namespace and a bundle have, and what a references query and a file view cost with
  them. And how many copy rows a month of its releases adds.
- What sbt can tell the plugin about a project's other builds, so the file can be
  written without compiling them.
- That an alias read by every viewer leaks nothing: it joins keys, and every row it
  finds is still filtered by the viewer's access.

## As implemented

- The migration is `V21__package_aliases.sql`: `snapshot_package_alias`, `package_copy`,
  the staging table `index_upload_alias`, and the views `resolvable_snapshot`,
  `package_copy_in_force`, `package_alias` (the aliases in force, both ways round) and
  `head_consumption` (decision 9), which `droppable_release_snapshot` reads.
- **A pair's smaller name is by the names' UTF-8 bytes** (`V24__alias_pair_byte_order.sql`,
  `PackageAlias.ordered`). V21's check was `name_a < name_b`, which a database evaluates
  under the collation it was created with, while ingest orders the pair before writing
  it. RDS's default, `en_US.UTF-8`, ignores punctuation at the first level, so a pair
  like `cont-management` and `content-activity` was written one way round and checked
  the other, and the ingest failed on every attempt. The check now names `COLLATE "C"`,
  and every pair written goes through `PackageAlias.ordered`. An order that Scala
  computes and SQL checks has to be one neither side's settings change: never a bare
  `<` on `text`, and never `String`'s own order. The tests' cluster is `C`, where the two
  agreed by accident, so the tests of this run in a database with a collation that
  ignores punctuation (`TestPostgres.Collation.Linguistic`).
- `createIndexUpload` takes `packageAliases: [{ name, alias, version, aliasVersion }]`;
  with both versions an entry is a copy. A `*.aliases.txt` line is two fields, or four in
  that order: the package, its version, the package it carries, that one's version.
  Fields are separated by tabs or spaces.
- **A symbol's names are a join.** `symbol.name_key` (`V23__Symbol_name_key`, a class,
  filled by `SymbolKeys.nameKey`) is the digest of a symbol's scheme and descriptors
  with no package in it, and the `symbol_twin` view pairs the rows of one name key whose
  packages `package_alias` pairs. So no alias key is computed when a query runs, and a
  name nothing has indexed a symbol under is not looked for, since nothing could be
  found under it. `resolution.SymbolNames` reads the view for the callers that go on in
  Scala (definitions, references). The implementations walk joins it inside its one
  recursive statement: the first implementation computed the alias keys in Scala and
  walked a level at a time from the api, holding every key of the hierarchy in memory,
  which this replaced.
- **A package's aliases are asked for by its name** (`V25__aliases_by_name.sql`). The
  first views joined `package_alias` on the name. Postgres does not push a join clause
  into a `UNION ALL` of joins, so each such join read every alias in force. The
  implementations walk asks for every key it reaches, inside its recursive statement,
  and with a registry's index in, `find_implementations` timed out. On a synthetic
  registry (ten thousand pairs in force, as many copies) one symbol's names took half a
  second, and a type with three thousand implementors did not answer in five minutes;
  they now take two milliseconds and a tenth of a second. Three things changed, none
  of them what a view contains:
  - `symbol_twin` asks in a `LATERAL` subquery, where the name is a value the subquery
    is planned with and reaches the indexes on the pairs' two names. `SymbolNames` asks
    the same way, once for each package of the keys it was given rather than through
    the view, which asks again for every symbol.
  - Whether a pair or a copy is in force is checked for that row, from its names to
    their packages to the snapshots that provide them. As joins the planner could start
    from the snapshots, which it costs by the average one. An average snapshot provides
    one package, and a registry's provides hundreds. `OFFSET 0` in those `EXISTS` is
    what keeps them filters, and has to stay.
  - The walk's page reads `target` once, from each target to the edges that point at
    it. It used to go from the implementors back, joining `target` to itself by root,
    which for one root is every implementor with every target.

  Anything new that needs a package's aliases asks for them by name in a `LATERAL`
  subquery, and for many symbols of few packages, once for each package. A test reads
  the plan (`RetentionViewsSuite`), since no answer changes when this goes wrong.
- **A stated copy is also a row of `snapshot_package_alias`**, whatever upload stated
  it, and a row of `package_copy` only from the default branch's upload or a release's.
- **References count a document once.** A source two builds share is one document with a
  symbol for each build at every position (ADR 0049), so its postings under two names of
  one package describe the same occurrences: the larger count stands, not their sum, and
  a range both symbols sit on is one location.
- **The admin's list leaves out a package by name**: any version of a package some
  repository states a copy for.
- **The fork's sbt plugin writes `<project>.aliases.txt`** into the targetroot
  (`ScipSbtPlugin.packageAliases`): the project's artifact at each version in
  `crossScalaVersions`, and the artifacts of every other project of the build with its
  organization and module name, whatever their platform or Scala version. A pair is
  written smaller name first; a project published under one name writes an empty file.
  sbt 2 keeps a platform (`sjs1`, `native0.5`) beside the cross version, on the module or
  as the project's `platform`, so the plugin adds its suffix itself, before the Scala one.
- **The fork no longer leaves Scala.js and Scala Native projects out of the index**, as
  it did when this was written (decision 1, and "What gets harder"). A module that exists
  for one of those platforms only was otherwise not indexed at all, so its references
  under a `_sjs1_3` name did not exist and an alias had nothing to join. A source a
  cross-project shares between platforms is described once for each project that
  compiles it: the JVM project's shard is the document (`*.scala-version.txt` carries
  each project's platform, and scip-java ranks JVM first), every other project writes a
  variant of it, and the aggregator adds each variant's global symbols and occurrences
  to that one document. So a class of a shared source is defined under each build's
  package name, and a reference under either resolves `EXACT`. The alias file is what
  joins the two names' references; the document would let the pair be inferred as well,
  and a stated pair is recorded as stated.
- **Run on Horizon's own build**, indexed by that fork and uploaded by the CLI to a
  local api and worker. `apiQueriesJVM` and `apiQueriesJS` each wrote the one line,
  `horizon-api-queries_3 ⇥ horizon-api-queries_sjs1_3`, which became a row of
  `snapshot_package_alias` in force in `package_alias`. The browser extension, the admin
  panel and the code viewer are Scala.js modules that use the Scala.js build: asked from
  the JVM name, find-references on `PersistedQuery#` lists their files with the JVM
  modules' (70 references in 18 files), and asked from the `_sjs1_3` name it lists the
  same, each shared occurrence counted once, and go-to-definition lands in the shared
  source, `EXACT` from either name (`APPROXIMATE` while the fork described a shared
  source for the JVM alone). Before, with an
  alias given as `--aliases` and a second repository whose symbols carried that name, the
  count went from 62 in one repository to 124 in two, and back once a later upload no
  longer stated it.
