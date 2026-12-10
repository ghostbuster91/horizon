# 0053: A repository that publishes nothing says so, and a symbol can be asked about in a repository

- **Status**: Accepted. It adds a way into spec §2 step 2 (the sentinel), a second
  spelling of it that keeps a package's name, and a way to name a symbol of it; changes
  what `Symbol.relationships` reads for a symbol named by its string; and withdraws the
  rule that a shipped query is never edited (ADR 0010, 0011, 0035, 0041, 0047). Tested
  against constructed indexes and rows, and end to end through the CLI, the worker and
  the tools; not yet run on a real pair of services.

## Context

A symbol is joined across repositories by its string (spec §1), on the premise that a
package at a version is the same code everywhere (spec §2). A build can break that
premise without anyone publishing anything:

- **sbt states coordinates for every project**, published or not (ADR 0048). So an sbt
  service never gets the `. .` sentinel that a Gradle or Maven build without
  `maven-publish` gets (notes §8, spec §7).
- **A module declared from a shared template has the same coordinates in every
  repository**: a code-generation subproject that is `com.example:generated-models_3:0.1.0`
  in each service of an organization. Each service generates into it the code for the
  schemas it uses, at the versions it pins.

Two services then define `scip-java maven maven/com.example/generated-models_3 0.1.0
orders/v1/OrdersApiGen#`, over different code. Read from the code, three things merge:

- **The exact step picks one of them**, the default branch's head indexed last
  (`DefinitionResolution`'s `exact`), and says `EXACT`. Whoever pushed last answers.
- **`symbol(text)` reads relationships from every snapshot at once.** With no snapshot to
  ask in, `SymbolRelationshipsDataSource` adds up the edges of every `ready` snapshot the
  viewer can read. `service-a`'s `OrdersApiGen#` implements the schema at 2.4.0 and
  `service-b`'s at 1.9.0 (the edges of ADR 0048), and the answer lists both for a class
  that implements one. The same union covers a pull request's snapshot and any head whose
  version string does not change with the commit, so it is not this case's alone.
- **References and the implementations walk join on `symbol_key`**, which is the package
  name and the descriptors: the callers of one service's class are counted with the
  other's, and the walk passes from one service's trait into the other's implementations.

A position answers correctly, because a definition in the asking snapshot wins (step 1).
A symbol string alone has no snapshot. And a sentinel symbol cannot be named by its
string at all: its hash has its repository in it (`ScipSymbol.Global.isRepoScoped`), so
`symbol(text)` refuses it and the tools say "use `at`".

The build cannot be changed: the coordinates come from the template, and nothing depends
on them being distinct, since the module is never published.

### Options considered

1. **Detect the collision**: a package at a version is colliding when more than one
   repository provides it, and a colliding package is treated as the sentinel. No build
   or upload changes. Rejected:
   - A Maven artifact's `repo` row (ADR 0037) and the library's own repository can both
     provide `mylib 1.2.3`, and so can a fork. Exact resolution into a library that is
     consumed would stop.
   - An index can define symbols under any package name (ADR 0051 decision 3). One
     upload would change what every other repository's navigation into that package
     answers, and its own next upload would not be what corrects it.
   - Computed over every repository, "colliding" tells a viewer that a repository they
     cannot read provides the package. Computed over what the viewer can read,
     resolution differs by viewer.
   - It is derived state: every writer that changes which snapshots resolution reads
     (ingest, `SnapshotGc`, `RefRetirement`, `HeadEnding`, `markRelease`) would maintain
     it.
2. **The upload names the packages** (`--local-package <name>`). A named package is safe
   to state for every repository of an organization, since it does nothing where the
   package is absent, and a repository that publishes a library keeps it. Not chosen: one
   switch that says one thing was preferred. Its cost is under "What gets harder".
3. **The package's version written as `.`**, the form scip-go writes for a module it
   cannot version (ADR 0044). The package keeps its name. Rejected: `symbol_hash` is then
   the repository's, but `symbol_key` is not (`SymbolKeys.symbolKey` scopes the sentinel
   package alone), so references and the walk would still join.
4. **The server rewrites**: `createIndexUpload` takes the statement, ingest applies it.
   Rejected: a staging column, a GraphQL argument and a pass in ingest, for what the
   CLI's merge already does to every document it writes.
5. **The build says so**: our scip-java fork's sbt plugin reads `publish / skip`. Not
   relied on: the template does not set it.
6. **Every package written as `. .`**, the sentinel as scip-java writes it. Built first,
   and replaced: the sentinel is one package for a repository, so two modules that each
   define `acme/Main#` became one symbol with two definitions. Go-to-definition from one
   module's code could land in the other's class, and their callers and supertypes were
   added up. An sbt build had kept them apart by their coordinates, so the flag took away
   what told them apart.

## Decision

1. **`horizon upload --all-packages-local` says the repository publishes nothing.** The
   CLI then writes every package its indexes define as a **local package**, in the one
   index it sends (ADR 0049). Nothing else is sent to say so.
   - **A local package is `./<name>`, with no version**: `maven/com.example/app_3 0.1.0`
     becomes `./maven/com.example/app .`. No package manager's names begin with `./`, so
     the form is never one a build resolved.
   - **Horizon reads a local package as the sentinel.** `ScipSymbol.Global.isSentinelPackage`
     is true of it (`PackageCoordinates.isLocal`), and every rule made for `. .` is asked
     through that: the repository in `symbol_hash` and in `symbol_key`, the stop in
     resolution, no `package` row, no alias. That is the whole server change.
   - **The name is kept so that two modules of a repository are two packages.** The
     package name is in the hash and in the key, so two modules' classes of one name are
     two symbols, as they were under the coordinates the build stated.
   - **The builds of one module share a local name**: the artifact's name without its
     platform's and Scala version's suffix (`CrossBuild`), so `app_3`, `app_2.13` and
     `app_sjs1_3` are `./maven/com.example/app`. A class of the sources they share is
     then one symbol. Under their own names they would be two, and nothing could join
     them, since a local package cannot be aliased.
   - **It has no version.** Nothing outside the repository resolves into it by one, and
     a version that changes with every commit would make every commit's symbols new rows.
   - **Which packages** is decided by definition occurrences in the indexes' documents:
     a package, at a version, some symbol of which a document defines. That is the rule
     ingest reads a snapshot's provided packages by. A `SymbolInformation` or an
     `external_symbols` entry never makes a package local, so a dependency's package is
     untouched, and an edge to one of its symbols (a generated class to the shape of a
     dependency's model, ADR 0048) still joins across repositories.
   - **Which symbols** is every symbol of those packages, wherever one is named: an
     occurrence, a symbol's own entry, its enclosing symbol, a relationship, a
     signature's occurrences, and the same fields of `external_symbols`. A symbol left
     under its old name would be another symbol than its own definition.
   - Two symbols that become one are written once. Two builds of a module define one
     class of a shared source under two package names (ADR 0049, 0051); under their one
     local name they are one symbol, with one occurrence for a range and roles and one
     entry carrying the relationships of both.
   - A package of unknown version (`example.com/m .`) that the indexes define is made
     local too (`./example.com/m .`). Its hash is already its repository's and its key is
     not.
   - The indexes are read twice, the first time for what they define.
   - **The CLI lists the packages it made local**, each with its local name, on stderr.
     A definition attributed to a dependency's package would make that package local,
     and navigation into the dependency would stop with nothing else to show for it; and
     two packages listed under one local name are one package from then on.
   - The upload's dependency list (ADR 0036) and its stated aliases (ADR 0051) leave out
     a package that was made local: it is no longer a package.
   - **Refused for a release.** A release is kept for the packages it provides to
     consumers (ADR 0050), and this one would provide none.
   - `--no-fill-text` does not stop it: the index is rewritten with or without its text.

2. **`symbol(text, in)` asks about a symbol in a repository.** `in` is a repository and
   optionally a revision, read as `Repository.snapshot` reads one: the default branch's
   head without it. The snapshot it names is the symbol's origin, exactly as the document
   is for a symbol reached by position:
   - the symbol is hashed with that repository, so a sentinel symbol, or one of a package
     of unknown version, is found;
   - a definition in that snapshot wins (step 1), then the steps as before;
   - its relationships are that snapshot's, and `REPOSITORY`-scoped references are that
     snapshot's.

   A repository or revision the viewer cannot read answers null, as a symbol they cannot
   read does. A `local N` is still not nameable: it means something inside one document.

3. **A symbol named by its string alone has the relationships of the snapshot its
   definition resolved to**, under the symbol found there, which for an answer through a
   copy, an alias or another version is not the one asked for. The signature and the
   documentation are already that definition's. Only a symbol that resolves nowhere is
   still answered from every snapshot the viewer can read: nothing defines it, so all
   there is to read is what the indexes that reference it state (ADR 0045).

4. **The tools take the repository.** `describe_symbol`, `find_references` and
   `find_implementations` take `in` (`repository`, `revision`) beside `symbol`. In the
   repository `horizon mcp` started in, with no revision, it is the checkout's newest
   indexed commit, as for `at`. `in` with `at` is refused: a position names its
   repository.

5. **A query is edited in place.** `McpSymbol`, `McpReferences` and `McpImplementations`
   gain the `$in` variable; no second query is registered beside each. A `horizon` built
   before the change sends a hash the api no longer knows and has to be upgraded. The
   client's message for that named the server as the older one, and now says that one of
   the two is. This withdraws "a query that has shipped is never edited" wherever it was
   stated: ADR 0010, 0011, 0035, 0041 and 0047.
   - The web clients take their hashes from the api (ADR 0042), and so always have their
     query. An installed browser extension still reads the answer as the query it was
     built with shaped it, so a field it reads is not taken away.

## Consequences

- **What gets easier**
  - A templated, unpublished module stops joining across repositories: definitions,
    references and the implementations walk are each repository's own, with no server
    change and no migration.
  - `find_implementations` on a schema shape lists each service's generated class as its
    own entry, with its repository, and does not pass through one into the other's
    hand-written implementations.
  - A sentinel symbol is nameable by its string, which an agent that has a symbol and no
    position needed before this.
  - `describe_symbol` by string no longer mixes the supertypes of a pull request, another
    version, or another repository with the ones of the definition it shows.
  - A repository's modules keep their names: a class is its module's, and a symbol
    string still says which module it is from.
- **What gets harder**
  - **It is all or nothing.** A repository that publishes a library and also has the
    templated module cannot use the flag, and its copy of that package keeps joining
    with the others'. Each repository's workflow, or its organization's sync repository
    (ADR 0029), has to know whether the repository publishes.
  - **The flag on a repository that does publish cuts every link into it**, and nothing
    refuses it: the list on stderr is the only sign.
  - **A second spelling of the sentinel.** Whatever recognises it has to ask
    `isSentinelPackage` or `PackageCoordinates.isLocal`; a comparison with `.` misses a
    local package.
  - **Two modules that state the same coordinates are still one package**: two builds of
    one repository indexed together, each with a module named alike. Nothing in the
    index tells them apart.
  - **The builds of one module are one package, read off a naming convention.** A class
    that each platform defines in its own sources (`jvm/Platform.scala`,
    `js/Platform.scala`) is one symbol with two definitions, and a module whose name
    only looks like another's build (`tool_3` beside `tool`) is merged with it. The
    CLI's list shows both.
  - **A local package is not in `package_provided_by`**, and its version is gone from
    the symbol strings.
  - **A Gradle or Maven build that states no coordinates is unchanged**: its modules are
    all `. .`, and two of them that define one name are still one symbol. The flag does
    nothing for it, since it defines no package.
  - **A string of such a symbol needs `in`.** Without it the tools answer that the
    string does not say whose symbol it is.
  - **Snapshots indexed before the flag keep the old names.** A default branch's head is
    replaced by the next push. A release already indexed stays joined until it is
    retired, and the flag never uploads another.
  - **An upload that bypasses the CLI is not covered.**
  - **A `horizon` older than its api fails on the three tools** until it is upgraded,
    and will again whenever a query it sends is edited.
  - **By its string alone, a symbol that two repositories still both define is answered
    from one of them**, the one the exact step takes. The answer is now one
    repository's throughout, and `definitions` lists the other; which one it is still
    follows the last push.
- **Invariants**
  - What makes a package local is a definition occurrence in a document of the upload.
    Never a description, and never anything the server works out.
  - After the rewrite no symbol is named under a package the indexes define: each is
    under that package's local name.
  - A local package is the sentinel to every rule. Anything new that treats the sentinel
    specially asks `isSentinelPackage`, and so treats a local package the same.
  - A local package's name is never compared with a published package's: `./x` is not `x`.
  - `symbol(text, in)` and a position in that snapshot answer alike.
  - Relationships are read from one snapshot, unless the symbol resolves nowhere.
  - Nothing detects that two repositories state the same coordinates, and nothing
    changes resolution on account of it.

## Not decided here

- **A list of packages more than one repository provides**, for an admin to find the
  repositories that need the flag. It would be a report, read under the viewer's access.
- **A flag for one package**, for the repository that publishes beside a templated
  module (option 2).
- **Relationships at a position on a symbol its snapshot does not define.** They are
  still the asking snapshot's own (`external_symbols`, which scip-java does not write),
  so a library's class reached from a consumer's file shows no supertypes, while the
  same class named by its string does. `symbol(text, in)` answers as the position does.
- **Removing the queries kept beside their replacements** under the old rule
  (`McpSearchSymbols`, `McpOccurrences`).

## As implemented

- The form is `PackageCoordinates.LocalPrefix`, `isLocal` and `localName`, in `scip`:
  `isSentinelPackage` and `classify` ask `isLocal`, and nothing else in the server
  changed for it. `PackageAlias.wellFormed` and `createIndexUpload`'s validation refuse
  a local name where they refused `.`.
- The rewrite is `LocalPackages`, in `scip-index` beside `ScipIndexMerge`, which runs its
  first pass for a single index too when asked. `Renaming` is the walk over every place a
  document names a symbol, shared with the `local N` renumbering. `RawFrames` hands each
  `external_symbols` entry to the rewrite instead of copying it.
- A document that names no symbol of a local package is written as the bytes it arrived
  as, and an index that defines no package comes out byte for byte.
- A path one index names twice is still two documents: the first pass counts shared paths
  only among several indexes, as before.
- `IndexFill.describeLocal` writes the CLI's lines; `ScipIndexMerge.Result.localPackages`
  is what they and the two filters read.
- `RepositoryResolver.snapshotAt` finds the snapshot `in` names, with the viewer's access.
  The symbol is then built with a `SymbolOrigin`, so no resolver learnt anything new.
- `ResolvedDefinitionView` carries the symbol found and its repository's organization,
  which the relationships are read under and the origin of each related symbol is made of.
- `Main.upload` is `horizon upload` over a client it is given, so that
  `CliEndToEndSuite` runs the command itself: two services built from one template and
  the repository of the model they generate from, uploaded, ingested and asked about
  through the tools.
- scip-java's dependency files do not list a build's own modules
  (`*.dependency-scopes.txt` has external dependencies only, and `DependencyLists` leaves
  a project's own output out of `*dependencies.txt`), so the filter on the dependency
  list is a guard.
