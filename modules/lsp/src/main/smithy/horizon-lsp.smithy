$version: "2"

// The LSP as Horizon speaks it (ADR 0010, 0012): the operations of lsp-smithy's LSP 3.18
// model (`lsp#…`) that Horizon answers, the ones it calls on the editor, and its own:
// `horizon/…` requests, and variants of the model's operations with the `null` results LSP
// allows. jsonrpclib serves `HorizonLanguageServer` and stubs `HorizonLanguageClient`.
namespace horizon.lsp.protocol

use alloy#nullable
use jsonrpclib#jsonRpc
use jsonrpclib#jsonRpcPayload
use jsonrpclib#jsonRpcRequest
use lsp#Exit
use lsp#HoverParams
use lsp#InitializeOp
use lsp#Location
use lsp#Progress
use lsp#Initialized
use lsp#ShutdownOp
use lsp#TextDocumentDefinitionOp
use lsp#TextDocumentDidChange
use lsp#TextDocumentDidClose
use lsp#TextDocumentDidOpen
use lsp#TextDocumentImplementationOp
use lsp#TextDocumentReferencesOp
use lsp#WindowShowMessage
use lsp#WorkDoneProgressCreateParams
use lsp#WorkspaceSymbolOp

/// What the editor calls on Horizon.
@jsonRpc
service HorizonLanguageServer {
    operations: [
        InitializeOp
        Initialized
        ShutdownOp
        Exit
        TextDocumentDidOpen
        TextDocumentDidChange
        TextDocumentDidClose
        TextDocumentDefinitionOp
        TextDocumentImplementationOp
        TextDocumentReferencesOp
        NullableHover
        WorkspaceSymbolOp
        ReadFile
        ListFiles
        ListAncestors
        SearchText
        ReadFiles
        FindFiles
    ]
}

/// What Horizon calls on the editor: messages, and the work-done progress of a request
/// still waiting on Horizon.
@jsonRpc
service HorizonLanguageClient {
    operations: [
        WindowShowMessage
        CreateWorkDoneProgress
        Progress
    ]
}

/// `textDocument/hover`, with the `null` result LSP allows. The model's own operation
/// requires a `Hover`, and an empty one shows as an empty popup next to the language
/// server's answer.
@jsonRpcRequest("textDocument/hover")
operation NullableHover {
    input := {
        @jsonRpcPayload
        @required
        params: HoverParams
    }

    output := {
        @jsonRpcPayload
        @required
        @nullable
        result: lsp#Hover
    }
}

/// `window/workDoneProgress/create`, answered with the `null` LSP gives it. The model's own
/// operation has no result, which jsonrpclib reads only from `{}`.
@jsonRpcRequest("window/workDoneProgress/create")
operation CreateWorkDoneProgress {
    input := {
        @jsonRpcPayload
        @required
        params: WorkDoneProgressCreateParams
    }

    output := {
        @jsonRpcPayload
        @required
        @nullable
        result: WorkDoneProgressCreated
    }
}

/// Nothing: what an editor answers `window/workDoneProgress/create` with, `null` or `{}`.
structure WorkDoneProgressCreated {}

/// `horizon/readFile { uri } → { text, languageId } | null`: how an editor shim opens a
/// `horizon:` location (ADR 0010; `editors/nvim` is one).
@jsonRpcRequest("horizon/readFile")
operation ReadFile {
    input := {
        @required
        uri: String
    }

    output := {
        @jsonRpcPayload
        @required
        @nullable
        result: ReadFileResult
    }
}

structure ReadFileResult {
    @required
    text: String

    @required
    languageId: String
}

/// `horizon/listFiles { uri } → { entries } | null`: the files and directories directly in
/// a directory of a snapshot, for an editor shim to browse from a file it has open. The
/// `uri` is a file's with a trailing slash, `horizon://owner/name@sha/dir/`, and
/// `horizon://owner/name@sha/` for the root. `null` is no such snapshot. Only indexed
/// files are known.
@jsonRpcRequest("horizon/listFiles")
operation ListFiles {
    input := {
        @required
        uri: String
    }

    output := {
        @jsonRpcPayload
        @required
        @nullable
        result: ListFilesResult
    }
}

structure ListFilesResult {
    /// Directories first, then by name.
    @required
    entries: ListFilesEntries
}

list ListFilesEntries {
    member: ListFilesEntry
}

structure ListFilesEntry {
    /// What to open: `horizon/readFile`'s `uri` for a file, `horizon/listFiles`'s for a
    /// directory.
    @required
    uri: String

    /// The last segment of its path.
    @required
    name: String

    @required
    isDirectory: Boolean
}

/// `horizon/listAncestors { uri } → { directories } | null`: every directory a file or
/// directory is in, the root first, each with its entries as `horizon/listFiles` lists them,
/// in one request: what an editor shim shows a file in its repository's tree with. `uri` is
/// `horizon/readFile`'s or `horizon/listFiles`'s; a directory is not among its own, and the
/// root's `directories` are empty. `null` is no such snapshot.
@jsonRpcRequest("horizon/listAncestors")
operation ListAncestors {
    input := {
        @required
        uri: String
    }

    output := {
        @jsonRpcPayload
        @required
        @nullable
        result: ListAncestorsResult
    }
}

structure ListAncestorsResult {
    @required
    directories: DirectoryListings
}

list DirectoryListings {
    member: DirectoryListing
}

structure DirectoryListing {
    /// The directory, as `horizon/listFiles` takes it.
    @required
    uri: String

    /// What `horizon/listFiles` answers for it.
    @required
    entries: ListFilesEntries
}

/// `horizon/searchText { query, ... } → { matches, truncated, fileCount }`: Horizon's
/// cross-repository text search (ADR 0039), what the `search_text` tool answers, for an
/// editor. Each repository is searched at its default branch's head only. A query Horizon
/// refuses (too short, a regex with nothing to index) is an error with its reason.
@jsonRpcRequest("horizon/searchText")
operation SearchText {
    input := {
        @jsonRpcPayload
        @required
        params: SearchTextParams
    }

    output := {
        @jsonRpcPayload
        @required
        result: SearchTextResult
    }
}

structure SearchTextParams {
    /// A substring, or an RE2 regular expression with `regex`. At least 3 characters.
    @required
    query: String

    /// `query` is an RE2 regular expression. False when absent.
    regex: Boolean

    /// Match case sensitively. False when absent.
    caseSensitive: Boolean

    /// Only this repository, `owner/name`.
    repository: String

    /// Not this repository, `owner/name`: the workspace's, say, which its own tools search.
    excludeRepository: String

    /// Only paths containing this, case-insensitively, or matching it as a glob (`*.conf`).
    path: String

    /// How many matches, at most 200. 50 when absent.
    limit: Integer
}

structure SearchTextResult {
    /// By repository and path.
    @required
    matches: SearchTextMatches

    /// More matched than `limit` or Horizon's per-file and per-search caps let through.
    @required
    truncated: Boolean

    /// How many files `matches` are in.
    @required
    fileCount: Integer
}

list SearchTextMatches {
    member: SearchTextMatch
}

structure SearchTextMatch {
    /// The `horizon:` file at the commit searched, and an empty range where the match
    /// starts: its length is not known for a regex.
    @required
    location: Location

    /// The matched line, cut down to a bounded width around the match.
    @required
    snippet: String
}

/// `horizon/readFiles { files } → { files }`: several files at once, what the `read_files`
/// tool reads, for an editor. Unlike `horizon/readFile`, a file is named by repository, path
/// and any revision (a branch, a tag, a commit), or none for the default branch's head —
/// in a workspace's own repository, the newest indexed ancestor of its `HEAD`. Answers come
/// in the order asked, each with the `uri` that opens it or the `error` saying why not. At
/// most 100 files.
@jsonRpcRequest("horizon/readFiles")
operation ReadFiles {
    input := {
        @jsonRpcPayload
        @required
        params: ReadFilesParams
    }

    output := {
        @jsonRpcPayload
        @required
        result: ReadFilesResult
    }
}

structure ReadFilesParams {
    @required
    files: ReadFilesRequests
}

list ReadFilesRequests {
    member: ReadFilesRequest
}

structure ReadFilesRequest {
    /// `owner/name`.
    @required
    repository: String

    /// From the repository root.
    @required
    path: String

    /// A commit SHA, branch or tag.
    revision: String
}

structure ReadFilesResult {
    @required
    files: ReadFilesFiles
}

list ReadFilesFiles {
    member: ReadFilesFile
}

/// A file read, or, with only `repository`, `path` and `error`, why it was not.
structure ReadFilesFile {
    /// As asked.
    @required
    repository: String

    /// As asked.
    @required
    path: String

    /// `horizon://owner/name@commit/path`, what `horizon/readFile` opens.
    uri: String

    /// The commit the file was read at.
    commit: String

    text: String

    languageId: String

    error: String
}

/// `horizon/findFiles { repository, query, ... } → { commit, files, truncated } | null`: the files of
/// one snapshot whose path contains `query`, case-insensitively, shortest paths first, what
/// the `find_files` tool answers, for an editor. The snapshot is named as
/// `horizon/readFiles` names one: by any revision, or none for the default branch's head —
/// in a workspace's own repository, the newest indexed ancestor of its `HEAD`. `null` is no
/// such repository or snapshot. Only the files Horizon has are known.
@jsonRpcRequest("horizon/findFiles")
operation FindFiles {
    input := {
        @jsonRpcPayload
        @required
        params: FindFilesParams
    }

    output := {
        @jsonRpcPayload
        @required
        @nullable
        result: FindFilesResult
    }
}

structure FindFilesParams {
    /// `owner/name`.
    @required
    repository: String

    /// Part of the path, at least 2 characters.
    @required
    query: String

    /// A commit SHA, branch or tag.
    revision: String

    /// How many files, at most 200. 50 when absent.
    limit: Integer
}

structure FindFilesResult {
    /// The commit searched.
    @required
    commit: String

    @required
    files: FindFilesFiles

    /// More files matched than `limit`. At a `limit` of 200 Horizon cannot say, and a full
    /// list counts as cut short.
    @required
    truncated: Boolean
}

list FindFilesFiles {
    member: FindFilesFile
}

structure FindFilesFile {
    /// `horizon://owner/name@commit/path`, what `horizon/readFile` opens.
    @required
    uri: String

    /// From the repository root.
    @required
    path: String
}
