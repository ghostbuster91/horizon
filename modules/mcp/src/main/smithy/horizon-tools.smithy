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
        DescribeSymbol
        FindReferences
        FindImplementations
        SymbolsAt
        ReadFile
        ListFiles
        ListRepositories
    ]
}

/// Search indexed code across every repository you can see for symbols (classes, methods,
/// fields, ...) whose name contains the query. Returns each match's SCIP symbol string,
/// which describe_symbol, find_references and find_implementations take, and where it is
/// defined. Use it to find where a type or method from another repository or library
/// lives.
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

/// Describe a symbol by its SCIP symbol string: its signature, documentation, the package
/// it belongs to and where it is defined (more than one place when several indexed
/// versions define it). Symbols local to a function (`local N`) and symbols of repositories
/// that publish no package cannot be looked up this way; symbols_at answers for those.
@mcpTool(name: "describe_symbol")
@readonly
operation DescribeSymbol {
    input := {
        /// A SCIP symbol string, as search_symbols and symbols_at return it.
        @required
        symbol: String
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

        @required
        definitions: Locations
    }
}

/// Find every place, across all repositories you can see, that references a symbol: the
/// files with a count per file, and the exact locations. Use it to find the callers of an
/// API in other repositories before changing it.
@mcpTool(name: "find_references")
@readonly
operation FindReferences {
    input := {
        /// A SCIP symbol string, as search_symbols and symbols_at return it.
        @required
        symbol: String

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
/// any depth.
@mcpTool(name: "find_implementations")
@readonly
operation FindImplementations {
    input := {
        /// A SCIP symbol string, as search_symbols and symbols_at return it.
        @required
        symbol: String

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
/// code you are reading (with read_file) to the symbols in it: pass a symbol string on to
/// describe_symbol, find_references or find_implementations.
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

        /// A commit SHA, branch or tag. Defaults to the repository's default branch.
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

        @required
        occurrences: Occurrences
    }
}

/// Read a file from an indexed repository at an indexed commit, with line numbers. Files
/// in other repositories (dependencies, other services) are not on your disk; this is how
/// to read them.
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

        /// A commit SHA, branch or tag. Defaults to the repository's default branch.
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

/// List one directory of an indexed repository: the files and subdirectories directly in
/// it.
@mcpTool(name: "list_files")
@readonly
operation ListFiles {
    input := {
        /// The repository, `owner/name`.
        @required
        repository: String

        /// The directory, from the repository root. Defaults to the root.
        path: String

        /// A commit SHA, branch or tag. Defaults to the repository's default branch.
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
