package horizon.queries

/** Every query `horizon mcp` sends (ADR 0011), registered by the api next to
  * [[LspQueries]] and checked against the schema by the same test. The same rule applies:
  * a query that has shipped is never edited, a new one is added.
  *
  * Unlike the editor's, these are keyed by symbol rather than by position wherever they
  * can be: an agent finds a symbol by name or reads it off a line (`McpOccurrences`), then
  * asks about the symbol string itself.
  */
object McpQueries {

  private val LocationFields: String =
    """fragment LocationFields on Location {
      |  repoOwner
      |  repoName
      |  path
      |  commitSha
      |  range { startLine startCharacter endLine endCharacter }
      |}""".stripMargin

  val SearchSymbols: PersistedQuery = PersistedQuery(
    "McpSearchSymbols",
    s"""query McpSearchSymbols($$query: String!, $$first: Int) {
       |  searchSymbols(query: $$query, first: $$first) {
       |    nodes { text displayName kind definition { ...LocationFields } }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val Symbol: PersistedQuery = PersistedQuery(
    "McpSymbol",
    s"""query McpSymbol($$text: String!) {
       |  symbol(text: $$text) {
       |    text
       |    displayName
       |    kind
       |    signature
       |    documentation
       |    package { name version }
       |    definitions { ...LocationFields }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val References: PersistedQuery = PersistedQuery(
    "McpReferences",
    s"""query McpReferences($$text: String!, $$first: Int, $$after: String,
       |                    $$exclude: RepositoryRefInput) {
       |  symbol(text: $$text) {
       |    references(first: $$first, after: $$after, excludeRepository: $$exclude) {
       |      totalCount
       |      groups { repoOwner repoName path count }
       |      nodes { ...LocationFields }
       |      pageInfo { hasNextPage endCursor }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val Implementations: PersistedQuery = PersistedQuery(
    "McpImplementations",
    s"""query McpImplementations($$text: String!, $$first: Int, $$after: String,
       |                         $$exclude: RepositoryRefInput) {
       |  symbol(text: $$text) {
       |    implementations(first: $$first, after: $$after, excludeRepository: $$exclude) {
       |      nodes { ...LocationFields }
       |      pageInfo { hasNextPage endCursor }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val Occurrences: PersistedQuery = PersistedQuery(
    "McpOccurrences",
    s"""query McpOccurrences($$owner: String!, $$name: String!, $$revision: String,
       |                     $$path: String!, $$startLine: Int!, $$endLine: Int!) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      commitSha
       |      document(path: $$path) {
       |        occurrences(startLine: $$startLine, endLine: $$endLine) {
       |          range { startLine startCharacter endLine endCharacter }
       |          isDefinition
       |          symbol { text displayName definition { ...LocationFields } }
       |        }
       |      }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val FileText: PersistedQuery = PersistedQuery(
    "McpFileText",
    """query McpFileText($owner: String!, $name: String!, $revision: String, $path: String!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      document(path: $path) { language text }
      |    }
      |  }
      |}""".stripMargin
  )

  val Tree: PersistedQuery = PersistedQuery(
    "McpTree",
    """query McpTree($owner: String!, $name: String!, $revision: String, $path: String) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      tree(path: $path) { path isDirectory }
      |    }
      |  }
      |}""".stripMargin
  )

  val Repositories: PersistedQuery = PersistedQuery(
    "McpRepositories",
    """query McpRepositories($query: String, $first: Int) {
      |  repositories(query: $query, first: $first) {
      |    nodes { owner name defaultBranch visibility }
      |  }
      |}""".stripMargin
  )

  val all: List[PersistedQuery] =
    List(
      SearchSymbols,
      Symbol,
      References,
      Implementations,
      Occurrences,
      FileText,
      Tree,
      Repositories
    )

  /** The allowlist as the api's persisted-query store takes it: hash → document text. */
  val byHash: Map[String, String] = all.map(query => query.hash -> query.text).toMap
}
