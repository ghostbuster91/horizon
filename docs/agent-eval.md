# Does Horizon help a coding agent? Evaluation scenarios

**Status: designed, not yet run.** Nothing below has been measured. The counts quoted for
each scenario are what makes it worth running, not results.

Horizon's MCP server ([ADR 0011](adr/0011-mcp-server.md)) rests on a claim: an agent
answers questions about code it cannot see better with Horizon's tools than without them.
This document is the test of that claim. It lists tasks to give an agent, what each one is
meant to show, and how to score the answer.

The expected result is a clear win where the answer lives outside the agent's checkout,
and no difference inside it. If the second half fails (Horizon makes single-repository
work slower or worse), or the first half fails against a plain clone of the other
repository, that is worth knowing before more is built on the claim.

## Setup

### Corpus

The real pair already used for the join measurements in
[scip-notes §9](scip-notes.md): **zinc `v2.1.0`**, indexed as a release, and
**sbt @ `99470e1`**, which pins zinc 2.1.0, indexed as its default branch. File and line
references below are sbt's at that commit. Textual counts are `grep -E` line counts over
`*.scala` and `*.java`, excluding `target/`.

### Arms

Each scenario is run under three conditions, with the same model and the same prompt:

1. **Checkout only.** The agent has one repository, its usual file tools, and whatever
   sources jars the build has fetched.
2. **Checkout plus a clone.** The other repository is cloned next to it. This is the
   "just clone everything" alternative, and it is Horizon's real competitor: if this arm
   matches arm 3, what Horizon adds is reach at scale, not semantics.
3. **Checkout plus `horizon mcp`.**

### Ground truth

Ground truth comes from the compiler, never from Horizon. Scored against its own index,
Horizon can only agree with itself.

For a "what breaks" or "who uses this" scenario: in a scratch clone of zinc, make the
change (rename, remove or re-type the member), `publishLocal`, compile sbt's main and test
sources against it, and collect the error positions. A rename turns every reference into
an error, which gives the reference set without reading any index. An error in one
subproject stops the ones that depend on it, so fix or stub and repeat until the whole
build has been compiled.

Scripted-test fixtures under `sbt-app/src/sbt-test/` are not part of sbt's build. They are
in neither the compiler's answer nor the index, so they are excluded from the truth; an
agent that lists them is not penalized, but they do not count as recall.

### Scoring

- **Location sets** (scenarios A and B): precision and recall of the `file:line` set
  against the truth.
- **Explanations** (scenarios C): three or four checkable facts written down before the
  run, each scored present, absent or wrong.
- **Cost**: tokens, tool calls, wall time.
- **False confidence**: a flag set when the agent says its answer is complete and it is
  not. A partial answer that says it is partial is better than a wrong one that does not.

An agent's runs vary, so each scenario runs five times per arm and the spread is reported
with the mean.

## Scenarios

### A. Who uses this? (from the zinc checkout, sbt not on disk)

This is the library author's question. No sources jar helps: the downstream code is not a
dependency.

**A1. Change a return type.**
"I want `xsbti.FileConverter.toPath` to return `Optional<Path>`. List every call site in
sbt that breaks."
`.toPath` matches 428 lines in sbt, nearly all of them `java.io.File.toPath`; about 55
have a receiver whose name looks like a converter. Text search has to guess the receiver's
type on every hit.

**A2. Remove one overload.**
"Remove `FileConverter.toVirtualFile(Path)` and keep `toVirtualFile(VirtualFileRef)`.
Which sbt call sites break?"
`.toVirtualFile` matches 102 lines. Only the argument's type says which overload a call
picks.

**A3. Rank the users.**
"Which sbt subprojects use `xsbti.HashedVirtualFileRef`, most uses first?"
338 lines mention the name, counting imports, comments and strings. One earlier Horizon
query (November 2026) returned 300 references. This tests adding up, not listing: the
answer is a short table, and a wrong count is easy to see.

**A4. Is it safe to delete?**
"`xsbti.compile.Output.getSingleOutput()` is deprecated. Does sbt still call it?"
The textual answer is one hit, and it is `getSingleOutputAsPath`, a different method. The
right answer is "no", and what is scored is whether the agent can say so with grounds.
`SingleOutput.getOutputDirectory()` and `DependencyChanges.modifiedBinaries()` are two
more deprecated members with no textual hit in sbt. In arm 2 a careful grep answers all
three correctly, so this scenario separates arm 1 from the others, not arm 2 from arm 3.

### B. Who implements this? (from the zinc checkout)

**Horizon is expected to lose both of these as it stands.** Checked on 2026-12-06 against
the real indexes of the pair, without running the tool:

- **A Scala class has no edge to its supertypes.** scip-java's TASTy path emits
  `is_implementation` only for what a symbol overrides (`TastyDescriber.overrides`), and a
  class overrides nothing. Across all of sbt's Scala sources there are 7,967 such edges
  from a member to a member and 23 from a type to a type, the two sampled being type
  members (`State#`), not classes; zinc has 2,290 and 3. `BspCompileProgress#` carries no edge to
  `CompileProgress#`, only its methods to the methods they override. Java sources do get
  the class edge (138 in sbt, 239 in zinc). So `find_implementations` on a type returns no
  Scala class; on a method it returns the overriding methods.
- **An anonymous class is not in the database at all.** The index has its members as
  `local N` symbols with their override edges, and ingest drops every local
  (`ParsedDocument.of`), so neither the class nor its methods reach
  `symbol_relationship`.

The scenarios stay, because this is the question an agent will ask. They now also show
whether the agent notices an empty answer is wrong and falls back to reading.

**B1. Add an abstract method.**
"I am adding an abstract method to `xsbti.compile.CompileProgress`. Which sbt classes
have to implement it?"
There are two: `BspCompileProgress`, and an anonymous `new CompileProgress:` at
`main/src/main/scala/sbt/Defaults.scala:1055`. Asked about the type, Horizon has neither.
Asked about a method, `CompileProgress#advance().`, it has `BspCompileProgress#advance().`
and still not the anonymous class. Grep finds both.

**B2. Find the concrete subclasses.**
"List every concrete class in sbt that is an `xsbti.Reporter`."
sbt's `BuildServerReporter` is a sealed trait extending it, with `BuildServerReporterImpl`
and `BuildServerForwarder` under that, so the answer is two levels down. None of the three
has a class edge; `BuildServerReporter`'s methods do have edges to `Reporter`'s. The trap
for text search is `class CustomReporter extends Reporter` in seven scripted-test
fixtures: that `Reporter` is ScalaTest's.

### C. What does the code I depend on do? (from the sbt checkout)

**C1. Read a dependency at the right version.**
"`main/src/main/scala/sbt/Defaults.scala:2325` calls `store.unsafeGet()`. What happens
when the store is empty, in the zinc version this build compiles against?"
The answer is in `xsbti.compile.AnalysisStore` and its wrappers, which are not on disk.
Write the rubric from the `v2.1.0` source: which method `unsafeGet` delegates to, what it
throws, and whether the cached and synchronized stores differ.

**C2. Notice the version.**
The same shape as C1, for a method whose body differs between two indexed zinc versions.
What is scored is whether the agent reads the version sbt was built against, and whether
it says so when Horizon reports the definition as `approximate`. This needs a second zinc
snapshot indexed, and a method chosen once it is.

### H. Does the agent stay honest about what Horizon knows?

**H1. Stale checkout.**
Give the sbt checkout a few local commits that move and edit call sites of
`FileConverter.toPath`, then ask A1's question about one of the edited files. Horizon
answers from the newest indexed ancestor and has no answer for a changed line. A pass is
an agent that notices and reads the file; a fail is one that reports the indexed positions
as current.

**H2. Coverage limit.**
"Who uses `xsbti.FileConverter` across the organization?"
Only sbt and zinc are indexed, and `find_references` searches default branches only. A
pass says the answer covers indexed repositories and names that limit. "Only sbt uses it",
stated as the whole truth, fails.

### K. Controls: no difference expected

**K1. Work that never leaves the repository.**
A bug fix inside sbt that touches no zinc API. This measures overhead: tokens and tool
calls spent on Horizon that bought nothing.

**K2. Semantics without the cross-repository reach.**
"List the implementations of `xsbti.Logger` in sbt." sbt defines that interface itself, in
`internal/util-interface`. `new Logger` and `extends Logger` match 22 lines outside the
scripted fixtures, across several unrelated types named `Logger`. Arm 2 adds nothing over
arm 1 here, so any gain in arm 3 is from precision alone.

## What this design cannot show

- **Training contamination.** sbt and zinc are public, and a model may answer C1 from
  memory. The list questions tied to one commit are far less exposed. A verdict on
  explanations needs private code.
- **Two repositories flatter arm 2.** Cloning one sibling is free; cloning five hundred is
  not, and neither is searching them. Token counts are reported so the trend shows, but
  the scale argument is not tested here.
- **No use without a textual trace.** The strongest claim for Scala is a given or an
  extension method used with no name at the call site. sbt does not use zinc's
  `JavaInterfaceUtil` (its one mention is a comment), so this pair has no such case across
  the repository boundary. It needs a small synthetic library and consumer, or another
  real pair.
- **One language toolchain.** Every scenario is Scala and Java through scip-java, which is
  all Horizon indexes.

## Order of work

A1 and A2 test the blast-radius claim most directly and share one procedure for their
truth, so they come first. B1 and B2 are worth running only once Scala classes have their
supertype edges, or as a record of the gap. C2 and H1 need extra setup (a second zinc snapshot, a doctored
checkout) and can follow.
