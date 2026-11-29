$version: "2"

// Vendored from polyvariant/smithy4s-mcp (Apache-2.0), trimmed to the server side: Horizon
// serves tools and asks the client nothing, so the elicitation half (`McpClientApi`,
// `mcpClientDefinition`, `mcpElicitation`) is left out.
namespace mcptraits

use jsonrpclib#jsonRpc
use jsonrpclib#jsonRpcRequest
use modelcontextprotocol#CallToolRequestParams
use modelcontextprotocol#CallToolResult
use modelcontextprotocol#InitializeRequestParams
use modelcontextprotocol#InitializeResult
use modelcontextprotocol#ListToolsResult
use modelcontextprotocol#PaginatedRequestParams

/// A service whose operations are MCP tools: `McpServer.instance` turns an implementation
/// of it into a `McpServerApi`, one tool per operation.
@protocolDefinition(
    traits: [mcpTool]
)
@trait(selector: "service")
@traitValidators({
    AllOpsAreTools: { selector: "~> operation:not([trait|mcptraits#mcpTool])", message: "All operations of MCP services must be tools" }
})
structure mcpServerDefinition {}

/// An operation served as an MCP tool. Its documentation becomes the tool's description,
/// its members' documentation the argument descriptions the model reads.
@trait(selector: "service[trait|mcptraits#mcpServerDefinition] ~> operation")
structure mcpTool {
    /// The tool's name. Without one, the operation's name is used.
    name: String
}

/// The MCP methods a server answers, as JSON-RPC operations jsonrpclib can serve.
@jsonRpc
service McpServerApi {
    operations: [
        Initialize
        ListTools
        CallTool
        Ping
    ]
}

@jsonRpcRequest("initialize")
operation Initialize {
    input: InitializeRequestParams
    output: InitializeResult
}

@jsonRpcRequest("tools/list")
operation ListTools {
    input: PaginatedRequestParams
    output: ListToolsResult
}

@jsonRpcRequest("tools/call")
operation CallTool {
    input: CallToolRequestParams
    output: CallToolResult
}

@jsonRpcRequest("ping")
operation Ping {}
