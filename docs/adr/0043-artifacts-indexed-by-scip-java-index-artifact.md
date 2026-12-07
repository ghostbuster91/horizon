# 0043: An artifact is indexed by `scip-java index-artifact`

- **Status**: Accepted
- **Supersedes**: [0037](0037-maven-artifacts-indexed-from-what-they-published.md) item 14,
  how an artifact is indexed, and its consequence about the Scala 3 path

## Context

ADR 0037 indexed a Scala 3 artifact by driving scip-java's TASTy reader from outside. The
reader looks for each source where the library's own build had it, and a sources jar
keeps them by package. So the indexer ran the reader once against an empty source root,
read the paths it wanted off its `no such file under` warnings, put each sources-jar
file at the longest tail of its path, and ran it again. ADR 0037 already said this
depended on the wording of a warning, and that scip-java should take a binary jar, a
sources jar and the dependencies itself.

It broke on the first library built with Mill. `com.disneystreaming.alloy:alloy-openapi_3`
compiles without `-sourceroot`, so its TASTy records absolute paths from the build's CI
machine (`/home/runner/work/alloy/alloy/modules/openapi/src/alloy/openapi/OpenEnums.scala`).
The reader refuses those with a different warning, `outside the source root`, and could
not have read them even if the indexer had understood it: no source root passed from
outside contains `/home/runner`. The job failed with "scip-java's TASTy reader named no
source file".

Our scip-java fork now has `scip-java index-artifact`. It takes the coordinates, the
binary jar, the sources jar and a dependencies file. It matches each recorded path to the
sources-jar file that is its longest tail inside the reader, for relative and absolute
paths alike, and resolves two recorded paths that claim one file by the classes the file
spells. It also compiles Java and runs the Kotlin indexer, so one artifact with sources in
several languages is indexed in all of them.

## Decision

1. **`ArtifactIndexBuilder` runs one `scip-java index-artifact`** for every artifact,
   whatever its language. Nothing in Horizon parses what scip-java prints any more; its
   output is only the failure's detail.
2. **Every input is given, so scip-java resolves nothing.** The jars are the ones
   `ArtifactSource` fetched from exactly the repositories the indexer was given (ADR 0037).
   `--no-default-repositories` is passed as well, so a change in what scip-java resolves
   still could not reach Maven Central behind the operator's back.
3. **The dependencies file lists the dependencies only**: `group⇥artifact⇥version⇥path`,
   so that a reference into one is attributed to it. The artifact's own coordinates are
   `--coordinates`.
4. **The sources are still unpacked into the work directory**, with ADR 0037's limits.
   Documents are named by their sources-jar path, and a Java document comes without its
   text, so the fill reads them from there.
5. **`ArtifactSources.unsupported` still decides what is not tried**: no sources jar, a
   Scala 2 library (no TASTy, only `.scala` sources), a sources jar with no source. Those
   stay `UNSUPPORTED` rather than becoming a `FAILED` scip-java run.
6. **The indexer checks at startup that its scip-java has `index-artifact`** (it runs
   `scip-java index-artifact --help`), and refuses to start otherwise. `--scip-java-lib`
   is gone: nothing looks for scip-java's jars any more.

## Consequences

- A library built without `-sourceroot` (Mill, or any build that leaves it out) indexes.
  `alloy-openapi_3:0.3.40` gives all 20 of its sources jar's Scala files.
- The indexer needs our fork's scip-java at a version that has `index-artifact`; upstream
  scip-java has no such command. An older one fails at startup, not on every job.
- How a recorded path becomes a document is scip-java's concern and is tested there
  (`PathTailTest`, `ArtifactConversionTest`), not by Horizon's suites, which still stand
  in for scip-java.
- A Scala 3 artifact with Java sources beside it now has those indexed too.
