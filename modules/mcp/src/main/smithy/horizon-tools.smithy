$version: "2"

// Horizon's MCP tools (ADR 0011). Each operation is one tool: its documentation is the
// description the model reads to decide when to call it, and each member's documentation
// describes that argument. They are written for the model, not for people reading the
// code.
//
// Conventions every tool shares, stated once in `McpServer`'s instructions as well:
// lines and columns are 1-based (as an editor and a file viewer number them), ranges are
// inclusive of both ends, repositories are `owner/name`.
namespace horizon.mcp.tools

use mcptraits#mcpServerDefinition
use mcptraits#mcpTool

@mcpServerDefinition
service HorizonTools {
    operations: [
        SearchSymbols
        SearchText
        DescribeSymbol
        FindReferences
        FindImplementations
        SymbolsAt
        ReadFile
        ReadFiles
        ListFiles
        FindFiles
        ListRepositories
        ListSnapshots
        FindDependents
    ]
}

/// Search indexed code across every repository you can see for symbols (classes, methods,
/// fields, ...) whose name contains the query. Returns each match's SCIP symbol string,
/// which describe_symbol, find_references and find_implementations take, and where it is
/// defined. Use it to find where a type or method from another repository or library
/// lives. A symbol of code that is not indexed (the JDK, a third-party library) is found
/// when indexed code uses it. It comes back once, with no `definition` and no `kind`, under
/// one of the versions its callers were built against; find_references on it lists the
/// callers of every version.
@mcpTool(name: "search_symbols")
@readonly
operation SearchSymbols {
    input := {
        /// Part of the symbol's name, e.g. `IncrementalCompiler` or `compileIncrementally`.
        /// At least 3 characters.
        @required
        query: String

        /// How many matches to return, at most 100.
        limit: Integer = 20
    }

    output := {
        @required
        symbols: SymbolHits
    }
}

/// Search file contents across every repository you can see — configs, build files, SQL
/// migrations, schemas, docs, and source code. Use this for Kafka topics, HTTP routes,
/// env vars, feature flags, config keys, SQL tables, and non-JVM files where
/// search_symbols and find_references cannot help. Each repository is searched on its
/// default branch head only, so results are not duplicated across branches or releases.
@mcpTool(name: "search_text")
@readonly
operation SearchText {
    input := {
        /// Substring to search for, or an RE2 regular expression when `regex` is true.
        /// At least 3 characters. For global searches without `repository`, must contain
        /// an indexable literal of at least 3 alphanumeric characters.
        @required
        query: String

        /// Treat `query` as an RE2 regular expression instead of a literal substring.
        regex: Boolean = false

        /// Match case sensitively. Defaults to case-insensitive.
        caseSensitive: Boolean = false

        /// Restrict the search to one repository (`owner/name`).
        repository: String

        /// Leave out matches inside this repository (`owner/name`), e.g. the one you
        /// are working in, which you can search locally.
        excludeRepository: String

        /// Filter file paths by substring or glob, e.g. `*.conf`, `db/migration/`,
        /// `build.sbt`.
        path: String

        /// How many matches to return, at most 200.
        limit: Integer = 50
    }

    output := {
        @required
        matches: TextMatches

        /// True when more matches exist beyond `limit`, per-file hit caps, or the
        /// candidate file cap. Narrow with `repository`, `path`, or a more specific query.
        @required
        truncated: Boolean

        /// Number of distinct files represented in `matches`.
        @required
        fileCount: Integer
    }
}

/// Describe a symbol: its signature, documentation, the package it belongs to, where it is
/// defined (more than one place when several indexed versions define it), and what it
/// implements or overrides. Name the symbol either by its SCIP symbol string (`symbol`,
/// with `in` when the string means something only inside one repository) or by a place it
/// occurs (`at`); give exactly one of `symbol` and `at`.
@mcpTool(name: "describe_symbol")
@readonly
operation DescribeSymbol {
    input := {
        /// A SCIP symbol string, as search_symbols and symbols_at return it. A symbol whose
        /// package name or version is `.` (`scip-java maven . . ...` or `scip-java maven
        /// ./maven/com.acme/app . ...`, the code of a repository that publishes no package;
        /// `scip-go gomod example.com/m . ...`, a module indexed without a version) is one
        /// repository's own: the same string is another symbol in another repository, so
        /// give `in` with it. A symbol local to a
        /// function (`local 3`) cannot be named this way: use `at`.
        symbol: String

        /// The repository to describe `symbol` in. Needed when the symbol's package name or
        /// version is `.`. For any other symbol it is optional, and the answer is then the
        /// symbol as that repository's code has it: its own definition of the symbol if it
        /// has one, with that definition's signature and supertypes.
        in: SymbolScope

        /// A place the symbol occurs, as read_file and symbols_at number it.
        at: FilePosition
    }

    output := {
        @required
        symbol: String

        displayName: String

        kind: String

        signature: String

        @required
        documentation: Strings

        package: PackageInfo

        /// The definition this symbol resolves to.
        definition: Location

        definitionPrecision: DefinitionPrecision

        /// Every indexed definition, one per repository and version that defines it.
        @required
        definitions: Locations

        /// What this symbol implements or overrides, one level up: a class's superclass
        /// and interfaces, the methods a method overrides, as the code `definition` points
        /// at declares them. Describe one in turn to walk further up; find_implementations
        /// walks down.
        @required
        supertypes: RelatedSymbols
    }
}

/// Find every place, across all repositories you can see, that references a symbol: the
/// files with a count per file, and the exact locations. Use it to find the callers of an
/// API in other repositories before changing it. Each repository is searched as its
/// default branch has it: code that is only on another branch or in an open pull request
/// is not included. Name the symbol either by its SCIP symbol string (`symbol`, with `in`
/// when the string means something only inside one repository) or by a place it occurs
/// (`at`); give exactly one of `symbol` and `at`.
@mcpTool(name: "find_references")
@readonly
operation FindReferences {
    input := {
        /// A SCIP symbol string, as search_symbols and symbols_at return it. A symbol whose
        /// package name or version is `.` (`scip-java maven . . ...` or `scip-java maven
        /// ./maven/com.acme/app . ...`, the code of a repository that publishes no package;
        /// `scip-go gomod example.com/m . ...`, a module indexed without a version) is one
        /// repository's own: the same string is another symbol in another repository, so
        /// give `in` with it. A symbol local to a
        /// function (`local 3`) cannot be named this way: use `at`.
        symbol: String

        /// The repository `symbol` belongs to. Needed when the symbol's package name or
        /// version is `.`: its references are then that repository's alone. It changes
        /// nothing for any other symbol, whose references are found in every repository.
        in: SymbolScope

        /// A place the symbol occurs, as read_file and symbols_at number it.
        at: FilePosition

        /// Leave out references inside this repository (`owner/name`), e.g. the one you
        /// are working in, whose references you can search locally.
        excludeRepository: String

        /// The most locations to return, at most 1000.
        limit: Integer = 100
    }

    output := {
        /// How many references there are in all, including those past `limit`.
        @required
        totalCount: Integer

        /// The files the returned locations are in, with how many references each holds.
        @required
        files: FileReferenceCounts

        @required
        locations: Locations

        /// True when there were more locations than `limit`.
        @required
        truncated: Boolean
    }
}

/// Find the implementations of an interface, trait, abstract class or method across all
/// repositories you can see: subclasses, implementing classes and overriding methods, at
/// any depth. describe_symbol's `supertypes` goes the other way. Each location names the
/// repository its implementation is in: two repositories that publish no package can each
/// have an implementation of the same name, and they are two entries. Name the symbol
/// either by its SCIP symbol string (`symbol`, with `in` when the string means something
/// only inside one repository) or by a place it occurs (`at`); give exactly one of `symbol`
/// and `at`.
@mcpTool(name: "find_implementations")
@readonly
operation FindImplementations {
    input := {
        /// A SCIP symbol string, as search_symbols and symbols_at return it. A symbol whose
        /// package name or version is `.` (`scip-java maven . . ...` or `scip-java maven
        /// ./maven/com.acme/app . ...`, the code of a repository that publishes no package;
        /// `scip-go gomod example.com/m . ...`, a module indexed without a version) is one
        /// repository's own: the same string is another symbol in another repository, so
        /// give `in` with it.
        symbol: String

        /// The repository `symbol` belongs to. Needed when the symbol's package name or
        /// version is `.`: its implementations are then that repository's alone. It
        /// changes nothing for any other symbol.
        in: SymbolScope

        /// A place the symbol occurs, as read_file and symbols_at number it.
        at: FilePosition

        /// Leave out implementations defined in this repository (`owner/name`).
        excludeRepository: String

        /// The most locations to return, at most 1000.
        limit: Integer = 100
    }

    output := {
        @required
        locations: Locations

        /// True when there were more implementations than `limit`.
        @required
        truncated: Boolean
    }
}

/// List the symbols referenced or defined on a line (or a range of lines) of an indexed
/// file, each with its SCIP symbol string and where it is defined. This is how to go from
/// code you are reading (with read_file) to the symbols in it: pass a symbol string, or the
/// occurrence's position as `at`, on to describe_symbol, find_references or
/// find_implementations. In the repository you are working in, with no `revision`, lines are
/// your checkout's: Horizon answers from the newest indexed ancestor of your HEAD and
/// translates the lines both ways. A line you have changed since has no answer. Elsewhere,
/// or with a `revision`, lines are that indexed commit's.
@mcpTool(name: "symbols_at")
@readonly
operation SymbolsAt {
    input := {
        /// The repository, `owner/name`.
        @required
        repository: String

        /// The file's path from the repository root.
        @required
        path: String

        /// A commit SHA, branch or tag. Defaults to the repository's default branch, or in
        /// the repository you are working in, to the newest indexed ancestor of your HEAD.
        revision: String

        /// The first line, 1-based.
        @required
        line: Integer

        /// The last line, inclusive. Defaults to `line`; at most 200 lines in one call.
        endLine: Integer
    }

    output := {
        /// The commit the answer is for.
        @required
        commit: String

        /// True when the lines are your checkout's, translated from `commit`'s. Locations in
        /// `definition` are always numbered as their own `commit` is.
        @required
        checkout: Boolean

        /// True when Horizon has only this file's definitions, which is so for a release
        /// indexed before releases kept everything: `occurrences` then lists the symbols
        /// defined on these lines, and nothing they reference. Read the code to see what it
        /// uses.
        @required
        definitionsOnly: Boolean

        @required
        occurrences: Occurrences
    }
}

/// Read a file from an indexed repository at an indexed commit, with line numbers. Covers
/// all tracked text files (sources, build files, configs, docs, migrations, ...), not only
/// compiled code. Files in other repositories (dependencies, other services) are not on
/// your disk; this is how to read them.
@mcpTool(name: "read_file")
@readonly
operation ReadFile {
    input := {
        /// The repository, `owner/name`.
        @required
        repository: String

        /// The file's path from the repository root.
        @required
        path: String

        /// A commit SHA, branch or tag. Defaults to the repository's default branch, or in
        /// the repository you are working in, to the newest indexed ancestor of your HEAD.
        revision: String

        /// The first line to return, 1-based.
        startLine: Integer = 1

        /// The last line to return, inclusive. Defaults to 2000 lines after startLine.
        endLine: Integer
    }

    output := {
        @required
        repository: String

        /// The commit the file was read at.
        @required
        commit: String

        @required
        path: String

        language: String

        @required
        startLine: Integer

        @required
        endLine: Integer

        /// How many lines the whole file has.
        @required
        totalLines: Integer

        /// The requested lines, each prefixed with its number and a tab.
        @required
        content: String
    }
}

/// Read several files, or parts of them, in one call, each numbered as read_file numbers
/// it. The files may be in different repositories and at different commits. Use it instead
/// of one read_file after another, e.g. to read the code around each location
/// find_references returned. A file that cannot be read gets an `error` of its own and does
/// not fail the others. At most 50 files, and 10000 lines in all: past that, files come
/// back with an error saying to read them in another call.
@mcpTool(name: "read_files")
@readonly
operation ReadFiles {
    input := {
        /// The files to read, at most 50.
        @required
        files: FileRequests
    }

    output := {
        /// One per requested file, in the order asked.
        @required
        files: FileContents
    }
}

/// One file to read, or a window of its lines.
structure FileRequest {
    /// The repository, `owner/name`.
    @required
    repository: String

    /// The file's path from the repository root.
    @required
    path: String

    /// A commit SHA, branch or tag, e.g. a location's `commit`. Defaults to the
    /// repository's default branch, or in the repository you are working in, to the newest
    /// indexed ancestor of your HEAD.
    revision: String

    /// The first line to return, 1-based.
    startLine: Integer = 1

    /// The last line to return, inclusive. Defaults to 2000 lines after startLine.
    endLine: Integer
}

list FileRequests {
    member: FileRequest
}

/// A file read_files read, or why it could not.
structure FileContent {
    @required
    repository: String

    @required
    path: String

    /// The commit the file was read at.
    commit: String

    language: String

    startLine: Integer

    endLine: Integer

    /// How many lines the whole file has.
    totalLines: Integer

    /// The requested lines, each prefixed with its number and a tab.
    content: String

    /// Why the file was not read. Only `repository` and `path` come with it.
    error: String
}

list FileContents {
    member: FileContent
}

/// List one directory of an indexed repository: the tracked text files and subdirectories
/// directly in it (sources, build files, configs, docs, migrations, ...).
@mcpTool(name: "list_files")
@readonly
operation ListFiles {
    input := {
        /// The repository, `owner/name`.
        @required
        repository: String

        /// The directory, from the repository root. Defaults to the root.
        path: String

        /// A commit SHA, branch or tag. Defaults to the repository's default branch, or in
        /// the repository you are working in, to the newest indexed ancestor of your HEAD.
        revision: String
    }

    output := {
        /// The commit listed.
        @required
        commit: String

        @required
        entries: TreeEntries
    }
}

/// Find files of an indexed repository by path: every tracked text file in the snapshot
/// whose path contains the query, case-insensitively, shortest paths first. E.g.
/// `FooService.java`, `build.sbt`, `src/main/resources/`. Includes sources, build files,
/// configs, docs, migrations, and other tracked text files — the same ones read_file and
/// list_files show; binaries and files over 1 MiB are omitted.
@mcpTool(name: "find_files")
@readonly
operation FindFiles {
    input := {
        /// The repository, `owner/name`.
        @required
        repository: String

        /// Part of the path, at least 2 characters.
        @required
        query: String

        /// A commit SHA, branch or tag. Defaults to the repository's default branch, or in
        /// the repository you are working in, to the newest indexed ancestor of your HEAD.
        revision: String

        /// How many paths to return, at most 200.
        limit: Integer = 50
    }

    output := {
        /// The commit searched.
        @required
        commit: String

        /// Paths from the repository root.
        @required
        paths: Strings

        /// True when more files matched than `limit`, so a file missing from `paths` may
        /// still exist: use a longer part of the path. At a `limit` of 200 a full list is
        /// reported as truncated, since it cannot be told whether more matched.
        @required
        truncated: Boolean
    }
}

/// List the commits of a repository Horizon has indexed, newest first: what `revision` can
/// name, how old the index is, and which commit Horizon answers your checkout from.
@mcpTool(name: "list_snapshots")
@readonly
operation ListSnapshots {
    input := {
        /// The repository, `owner/name`.
        @required
        repository: String

        /// How many to return, at most 100.
        limit: Integer = 20
    }

    output := {
        @required
        repository: String

        /// What an omitted `revision` means, outside the repository you are working in.
        @required
        defaultBranch: String

        /// When this is the repository you are working in: the indexed commit Horizon
        /// answers your checkout from, the newest indexed ancestor of your HEAD. Absent when
        /// none of your last 256 first-parent commits is indexed.
        checkoutCommit: String

        @required
        snapshots: Snapshots
    }
}

/// List the repositories Horizon has indexed that you can see, optionally only those whose
/// name contains a query.
@mcpTool(name: "list_repositories")
@readonly
operation ListRepositories {
    input := {
        /// Part of the repository's `owner/name`.
        query: String

        /// How many to return, at most 200.
        limit: Integer = 50
    }

    output := {
        @required
        repositories: Repositories
    }
}

/// Find the repositories that depend on a library, for example to see which ones a
/// security advisory affects. Answered from each repository's default branch and its
/// build's full resolved dependency list: transitive and runtime-only dependencies count,
/// and so do test-only ones unless `excludeTestOnly` is set. Give `version` for one
/// version, or `atLeast` and `below` for an advisory's affected range; neither, for every
/// version. Each version comes with the scope the build put it in, where the build tool
/// said: compile, runtime, provided or test. `unknownCount` repositories
/// have no dependency list: they may be affected too, Horizon cannot tell. To see whether
/// a dependent actually calls the vulnerable code, use find_references on that symbol.
@mcpTool(name: "find_dependents")
@readonly
operation FindDependents {
    input := {
        /// The library, as Maven names it, `group:artifact` (e.g.
        /// `org.apache.logging.log4j:log4j-core`), or as Horizon does,
        /// `maven/group/artifact`.
        @required
        package: String

        /// Exactly this version.
        version: String

        /// The lowest affected version, inclusive.
        atLeast: String

        /// The first version not affected: only versions below it count.
        below: String

        /// Leave out a library the build uses only in tests. One whose scope the build
        /// tool did not record is never left out.
        excludeTestOnly: Boolean = false

        /// How many repositories to return, at most 200.
        limit: Integer = 200
    }

    output := {
        /// How many repositories you can see depend on it; more than `dependents` lists
        /// when that was cut at `limit`.
        @required
        repositoryCount: Integer

        /// Repositories you can see whose default branch has no dependency list, so
        /// whether they depend on it is unknown.
        @required
        unknownCount: Integer

        @required
        dependents: Dependents
    }
}

/// A repository whose default branch's build resolves the library.
structure DependentInfo {
    /// `owner/name`.
    @required
    repository: String

    /// The indexed commit of its default branch this comes from.
    @required
    commit: String

    /// The versions of the library its build resolves, of those asked about. Several
    /// projects of one build can resolve different ones.
    @required
    versions: ResolvedVersions
}

/// A version of the library a build resolves.
structure ResolvedVersion {
    @required
    version: String

    /// `compile` and `runtime`: shipped. `provided`: compiled against, supplied by
    /// whatever runs it. `test`: only tests use it. Absent when the build tool did not say,
    /// which is not the same as test.
    scope: String
}

list ResolvedVersions {
    member: ResolvedVersion
}

list Dependents {
    member: DependentInfo
}

/// An indexed commit.
structure SnapshotInfo {
    @required
    commit: String

    /// The ref CI indexed it from, e.g. `refs/heads/main` or `refs/tags/v1.2.3`; its short
    /// name works as a `revision` too.
    @required
    ref: String

    @required
    kind: SnapshotKind

    /// When it was indexed, ISO-8601.
    indexedAt: String
}

list Snapshots {
    member: SnapshotInfo
}

/// `branch_head`: a branch's commit. `release`: a published version, kept for as long as
/// indexed code is built against it.
enum SnapshotKind {
    BRANCH_HEAD = "branch_head"
    RELEASE = "release"
}

/// The repository a symbol named by its string is asked about in.
structure SymbolScope {
    /// The repository, `owner/name`: the `repository` of the location the symbol came with.
    @required
    repository: String

    /// A commit SHA, branch or tag: the `commit` of the location the symbol came with.
    /// Omitted, the repository's default branch, or in the repository you are working in,
    /// the newest indexed commit of your checkout.
    revision: String
}

/// A place in an indexed file where a symbol occurs: any column of the symbol's name.
structure FilePosition {
    /// The repository, `owner/name`.
    @required
    repository: String

    /// The file's path from the repository root.
    @required
    path: String

    /// A commit SHA, branch or tag. Pass the `commit` of the location the position came
    /// from. Omitted, the repository's default branch, or in the repository you are
    /// working in, your checkout: `line` is then your file's line, as symbols_at says.
    revision: String

    /// 1-based.
    @required
    line: Integer

    /// 1-based.
    @required
    column: Integer
}

/// How a definition was found. `exact`: the very version the code was built against.
/// `approximate`: that version is not indexed, so this is the same symbol in another
/// version of its package, whose signature may differ.
enum DefinitionPrecision {
    EXACT = "exact"
    APPROXIMATE = "approximate"
}

/// A symbol another one implements or overrides.
structure RelatedSymbol {
    /// The SCIP symbol string.
    @required
    symbol: String

    displayName: String

    definition: Location
}

list RelatedSymbols {
    member: RelatedSymbol
}

/// A place in an indexed file. Lines and columns are 1-based; the end is inclusive.
structure Location {
    /// `owner/name`.
    @required
    repository: String

    @required
    path: String

    /// The commit the location belongs to: pass it as `revision` to read_file.
    @required
    commit: String

    @required
    line: Integer

    @required
    column: Integer

    @required
    endLine: Integer

    @required
    endColumn: Integer
}

list Locations {
    member: Location
}

list Strings {
    member: String
}

structure SymbolHit {
    /// The SCIP symbol string.
    @required
    symbol: String

    displayName: String

    kind: String

    definition: Location

    definitionPrecision: DefinitionPrecision
}

list SymbolHits {
    member: SymbolHit
}

/// A published package: Maven coordinates for JVM code (`group:artifact`).
structure PackageInfo {
    @required
    name: String

    @required
    version: String
}

structure FileReferenceCount {
    @required
    repository: String

    @required
    path: String

    @required
    count: Integer
}

list FileReferenceCounts {
    member: FileReferenceCount
}

structure Occurrence {
    /// The SCIP symbol string.
    @required
    symbol: String

    displayName: String

    /// True when the symbol is defined here rather than referenced.
    @required
    isDefinition: Boolean

    @required
    line: Integer

    @required
    column: Integer

    @required
    endLine: Integer

    @required
    endColumn: Integer

    /// Where the symbol is defined, when Horizon knows.
    definition: Location

    definitionPrecision: DefinitionPrecision
}

list Occurrences {
    member: Occurrence
}

structure TreeEntry {
    /// The path from the repository root.
    @required
    path: String

    @required
    isDirectory: Boolean
}

list TreeEntries {
    member: TreeEntry
}

structure RepositoryInfo {
    /// `owner/name`.
    @required
    repository: String

    @required
    defaultBranch: String

    @required
    visibility: String
}

list Repositories {
    member: RepositoryInfo
}

/// One text search match. `line` and `column` are 1-based.
structure TextMatch {
    /// `owner/name`.
    @required
    repository: String

    /// The file's path from the repository root.
    @required
    path: String

    /// The commit the match belongs to: pass it as `revision` to read_file.
    @required
    commit: String

    /// 1-based line number.
    @required
    line: Integer

    /// 1-based column of the match start.
    @required
    column: Integer

    /// The matching line text (bounded for very long lines).
    @required
    snippet: String
}

list TextMatches {
    member: TextMatch
}
