$version: "2"

// The LSP as Horizon speaks it (ADR 0010, 0012): the operations of lsp-smithy's LSP 3.18
// model (`lsp#…`) that Horizon answers, the ones it calls on the editor, and two of its
// own. jsonrpclib serves `HorizonLanguageServer` and stubs `HorizonLanguageClient`.
namespace horizon.lsp.protocol

use alloy#nullable
use jsonrpclib#jsonRpc
use jsonrpclib#jsonRpcPayload
use jsonrpclib#jsonRpcRequest
use lsp#Exit
use lsp#HoverParams
use lsp#InitializeOp
use lsp#Initialized
use lsp#ShutdownOp
use lsp#TextDocumentDefinitionOp
use lsp#TextDocumentDidChange
use lsp#TextDocumentDidClose
use lsp#TextDocumentDidOpen
use lsp#TextDocumentImplementationOp
use lsp#TextDocumentReferencesOp
use lsp#WindowShowMessage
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
    ]
}

/// What Horizon calls on the editor.
@jsonRpc
service HorizonLanguageClient {
    operations: [
        WindowShowMessage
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
