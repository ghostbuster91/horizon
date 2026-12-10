package horizon.queries

/** Every query `horizon mcp` sends (ADR 0011), registered by the api next to
  * [[LspQueries]] and checked against the schema by the same test. A query is edited in
  * place when what it asks changes (ADR 0053): a `horizon` older than the api then has to
  * be upgraded, and is told so.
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

  private val SymbolFields: String =
    """fragment SymbolFields on Symbol {
      |  text
      |  displayName
      |  kind
      |  signature
      |  documentation
      |  package { name version }
      |  definition { ...LocationFields }
      |  resolution
      |  definitions { ...LocationFields }
      |  relationships {
      |    isImplementation
      |    symbol { text displayName definition { ...LocationFields } }
      |  }
      |}""".stripMargin

  /** The symbol at a position, for the tools' `at` form: one of these per symbol query. */
  private def at(operation: String, variables: String, selection: String): String =
    s"""query $operation($$owner: String!, $$name: String!, $$revision: String, $$path: String!,
       |  $$line: Int!, $$character: Int!$variables) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      commitSha
       |      document(path: $$path) {
       |        symbol(line: $$line, character: $$character) $selection
       |      }
       |    }
       |  }
       |}""".stripMargin

  private val PageVariables: String =
    ", $first: Int, $after: String, $exclude: RepositoryRefInput"

  private val ReferencesSelection: String =
    """{
      |  references(first: $first, after: $after, excludeRepository: $exclude) {
      |    totalCount
      |    groups { repoOwner repoName path count }
      |    nodes { ...LocationFields }
      |    pageInfo { hasNextPage endCursor }
      |  }
      |}""".stripMargin

  private val ImplementationsSelection: String =
    """{
      |  implementations(first: $first, after: $after, excludeRepository: $exclude) {
      |    nodes { ...LocationFields }
      |    pageInfo { hasNextPage endCursor }
      |  }
      |}""".stripMargin

  val SearchSymbols: PersistedQuery = PersistedQuery(
    "McpSearchSymbols",
    s"""query McpSearchSymbols($$query: String!, $$first: Int) {
       |  searchSymbols(query: $$query, first: $$first) {
       |    nodes { text displayName kind definition { ...LocationFields } resolution }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  /** What `search_symbols` sends since undefined symbols became searchable: the same
    * fields as [[SearchSymbols]], which stays registered for the binaries that send it.
    */
  val SearchAllSymbols: PersistedQuery = PersistedQuery(
    "McpSearchAllSymbols",
    s"""query McpSearchAllSymbols($$query: String!, $$first: Int) {
       |  searchSymbols(query: $$query, first: $$first, includeUndefined: true) {
       |    nodes { text displayName kind definition { ...LocationFields } resolution }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val Symbol: PersistedQuery = PersistedQuery(
    "McpSymbol",
    s"""query McpSymbol($$text: String!, $$in: SymbolRepositoryInput) {
       |  symbol(text: $$text, in: $$in) { ...SymbolFields }
       |}
       |$SymbolFields
       |$LocationFields""".stripMargin
  )

  val SymbolAt: PersistedQuery = PersistedQuery(
    "McpSymbolAt",
    s"""${at("McpSymbolAt", "", "{ ...SymbolFields }")}
       |$SymbolFields
       |$LocationFields""".stripMargin
  )

  val References: PersistedQuery = PersistedQuery(
    "McpReferences",
    s"""query McpReferences($$text: String!, $$in: SymbolRepositoryInput$PageVariables) {
       |  symbol(text: $$text, in: $$in) $ReferencesSelection
       |}
       |$LocationFields""".stripMargin
  )

  val ReferencesAt: PersistedQuery = PersistedQuery(
    "McpReferencesAt",
    s"""${at("McpReferencesAt", PageVariables, ReferencesSelection)}
       |$LocationFields""".stripMargin
  )

  val Implementations: PersistedQuery = PersistedQuery(
    "McpImplementations",
    s"""query McpImplementations($$text: String!, $$in: SymbolRepositoryInput$PageVariables) {
       |  symbol(text: $$text, in: $$in) $ImplementationsSelection
       |}
       |$LocationFields""".stripMargin
  )

  val ImplementationsAt: PersistedQuery = PersistedQuery(
    "McpImplementationsAt",
    s"""${at("McpImplementationsAt", PageVariables, ImplementationsSelection)}
       |$LocationFields""".stripMargin
  )

  val Occurrences: PersistedQuery = PersistedQuery(
    "McpOccurrences",
    s"""query McpOccurrences($$owner: String!, $$name: String!, $$revision: String,
       |                     $$path: String!, $$startLine: Int!, $$endLine: Int!) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      commitSha
       |      kind
       |      document(path: $$path) {
       |        occurrences(startLine: $$startLine, endLine: $$endLine) {
       |          range { startLine startCharacter endLine endCharacter }
       |          isDefinition
       |          symbol { text displayName definition { ...LocationFields } resolution }
       |        }
       |      }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  /** What `symbols_at` sends since a release keeps its occurrences (ADR 0038): whether a
    * file has only its definitions is the document's to say, not the snapshot's kind.
    * [[Occurrences]] stays registered for the binaries that send it.
    */
  val DocumentOccurrences: PersistedQuery = PersistedQuery(
    "McpDocumentOccurrences",
    s"""query McpDocumentOccurrences($$owner: String!, $$name: String!, $$revision: String,
       |                             $$path: String!, $$startLine: Int!, $$endLine: Int!) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      commitSha
       |      document(path: $$path) {
       |        definitionsOnly
       |        occurrences(startLine: $$startLine, endLine: $$endLine) {
       |          range { startLine startCharacter endLine endCharacter }
       |          isDefinition
       |          symbol { text displayName definition { ...LocationFields } resolution }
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

  /** Several files of one snapshot at once, for read_files: one request per repository and
    * revision rather than one per file.
    */
  val FileTexts: PersistedQuery = PersistedQuery(
    "McpFileTexts",
    """query McpFileTexts($owner: String!, $name: String!, $revision: String,
      |  $paths: [String!]!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      documents(paths: $paths) { path language text }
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

  val Files: PersistedQuery = PersistedQuery(
    "McpFiles",
    """query McpFiles($owner: String!, $name: String!, $revision: String, $query: String!,
      |  $first: Int) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      files(query: $query, first: $first)
      |    }
      |  }
      |}""".stripMargin
  )

  val Snapshots: PersistedQuery = PersistedQuery(
    "McpSnapshots",
    """query McpSnapshots($owner: String!, $name: String!, $first: Int) {
      |  repository(owner: $owner, name: $name) {
      |    owner
      |    name
      |    defaultBranch
      |    snapshots(first: $first) { nodes { commitSha ref kind indexedAt } }
      |  }
      |}""".stripMargin
  )

  /** The newest indexed commit of the agent's checkout: the first of `HEAD`'s first-parent
    * ancestry with a snapshot (ADR 0010's lookup, for ADR 0011's checkout).
    */
  val NearestSnapshot: PersistedQuery = PersistedQuery(
    "McpNearestSnapshot",
    """query McpNearestSnapshot($owner: String!, $name: String!, $commits: [String!]!) {
      |  repository(owner: $owner, name: $name) {
      |    nearestSnapshot(commits: $commits) { commitSha }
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

  /** ADR 0036: the repositories whose default branch's build resolves a package. */
  val PackageDependents: PersistedQuery = PersistedQuery(
    "McpPackageDependents",
    """query McpPackageDependents(
      |  $name: String!, $version: String, $atLeast: String, $below: String,
      |  $excludeScopes: [DependencyScope!], $first: Int
      |) {
      |  packageDependents(
      |    name: $name, version: $version, atLeast: $atLeast, below: $below,
      |    excludeScopes: $excludeScopes, first: $first
      |  ) {
      |    nodes { repoOwner repoName commitSha resolved { version scope } }
      |    repositoryCount
      |    repositoriesWithoutDependencyList
      |  }
      |}""".stripMargin
  )

  /** ADR 0039: cross-repository text search across default-branch heads. */
  val SearchText: PersistedQuery = PersistedQuery(
    "McpSearchText",
    """query McpSearchText($query: String!, $regex: Boolean, $caseSensitive: Boolean,
      |  $repository: RepositoryRefInput, $exclude: RepositoryRefInput, $path: String,
      |  $first: Int) {
      |  searchText(
      |    query: $query,
      |    regex: $regex,
      |    caseSensitive: $caseSensitive,
      |    repository: $repository,
      |    excludeRepository: $exclude,
      |    path: $path,
      |    first: $first
      |  ) {
      |    truncated
      |    fileCount
      |    matches { repoOwner repoName path commitSha line column snippet }
      |  }
      |}""".stripMargin
  )

  val all: List[PersistedQuery] =
    List(
      SearchSymbols,
      SearchAllSymbols,
      SearchText,
      Symbol,
      SymbolAt,
      References,
      ReferencesAt,
      Implementations,
      ImplementationsAt,
      Occurrences,
      DocumentOccurrences,
      FileText,
      FileTexts,
      Tree,
      Files,
      Snapshots,
      NearestSnapshot,
      Repositories,
      PackageDependents
    )
}
