package horizon.queries

/** Every query `horizon lsp` sends (ADR 0010). They live here, in a module both `api` and
  * `lsp` depend on, so the api registers the exact text the editor hashes. An editor
  * therefore never spends the ad-hoc budget, and the api's test suite validates each
  * document against the schema, so a schema change that breaks one fails the build
  * rather than an installed editor.
  *
  * Changing the text of a query changes its hash: a `horizon` built before the change
  * stops matching it, and is told to upgrade. That is accepted (ADR 0053): a query is
  * edited in place when what it asks changes, and no copy of the old one is kept.
  */
object LspQueries {

  private val LocationFields: String =
    """fragment LocationFields on Location {
      |  repoOwner
      |  repoName
      |  path
      |  commitSha
      |  range { startLine startCharacter endLine endCharacter }
      |}""".stripMargin

  val Viewer: PersistedQuery =
    PersistedQuery("Viewer", "query Viewer { viewer { login } }")

  val NearestSnapshot: PersistedQuery = PersistedQuery(
    "NearestSnapshot",
    """query NearestSnapshot($owner: String!, $name: String!, $commits: [String!]!) {
      |  repository(owner: $owner, name: $name) {
      |    nearestSnapshot(commits: $commits) { commitSha }
      |  }
      |}""".stripMargin
  )

  val DocumentText: PersistedQuery = PersistedQuery(
    "DocumentText",
    """query DocumentText($owner: String!, $name: String!, $revision: String!, $path: String!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      document(path: $path) { language text }
      |    }
      |  }
      |}""".stripMargin
  )

  val Definition: PersistedQuery = PersistedQuery(
    "Definition",
    s"""query Definition($$owner: String!, $$name: String!, $$revision: String!, $$path: String!,
       |                 $$line: Int!, $$character: Int!) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      document(path: $$path) {
       |        definition(line: $$line, character: $$character) { ...LocationFields }
       |      }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val References: PersistedQuery = PersistedQuery(
    "References",
    s"""query References($$owner: String!, $$name: String!, $$revision: String!, $$path: String!,
       |                 $$line: Int!, $$character: Int!, $$first: Int, $$after: String,
       |                 $$exclude: RepositoryRefInput) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      document(path: $$path) {
       |        references(line: $$line, character: $$character, first: $$first, after: $$after,
       |                   excludeRepository: $$exclude) {
       |          totalCount
       |          nodes { ...LocationFields }
       |          pageInfo { hasNextPage endCursor }
       |        }
       |      }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val Implementations: PersistedQuery = PersistedQuery(
    "Implementations",
    s"""query Implementations($$owner: String!, $$name: String!, $$revision: String!,
       |                      $$path: String!, $$line: Int!, $$character: Int!, $$first: Int,
       |                      $$after: String, $$exclude: RepositoryRefInput) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      document(path: $$path) {
       |        implementations(line: $$line, character: $$character, first: $$first,
       |                        after: $$after, excludeRepository: $$exclude) {
       |          nodes { ...LocationFields }
       |          pageInfo { hasNextPage endCursor }
       |        }
       |      }
       |    }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  val Hover: PersistedQuery = PersistedQuery(
    "Hover",
    """query Hover($owner: String!, $name: String!, $revision: String!, $path: String!,
      |            $line: Int!, $character: Int!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      document(path: $path) {
      |        hover(line: $line, character: $character) { displayName signature documentation }
      |      }
      |    }
      |  }
      |}""".stripMargin
  )

  val SearchSymbols: PersistedQuery = PersistedQuery(
    "SearchSymbols",
    s"""query SearchSymbols($$query: String!, $$first: Int) {
       |  searchSymbols(query: $$query, first: $$first) {
       |    nodes { displayName kind definition { ...LocationFields } }
       |  }
       |}
       |$LocationFields""".stripMargin
  )

  /** One directory of a snapshot, the root's for no `path`: `horizon/listFiles`. */
  val Tree: PersistedQuery = PersistedQuery(
    "Tree",
    """query Tree($owner: String!, $name: String!, $revision: String!, $path: String) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      tree(path: $path) { path isDirectory }
      |    }
      |  }
      |}""".stripMargin
  )

  /** Several directories of a snapshot, `""` for the root: `horizon/listAncestors`, every
    * directory above a file in one request.
    */
  val Trees: PersistedQuery = PersistedQuery(
    "Trees",
    """query Trees($owner: String!, $name: String!, $revision: String!, $paths: [String!]!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      trees(paths: $paths) { path entries { path isDirectory } }
      |    }
      |  }
      |}""".stripMargin
  )

  /** `horizon/searchText` (ADR 0039): the search `search_text` makes, each repository at its
    * default branch's head.
    */
  val SearchText: PersistedQuery = PersistedQuery(
    "SearchText",
    """query SearchText($query: String!, $regex: Boolean, $caseSensitive: Boolean,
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

  /** `horizon/readFiles`: several files of one snapshot, named by any revision or none (the
    * default branch's head), and the commit that names.
    */
  val FileTexts: PersistedQuery = PersistedQuery(
    "FileTexts",
    """query FileTexts($owner: String!, $name: String!, $revision: String, $paths: [String!]!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      documents(paths: $paths) { path language text }
      |    }
      |  }
      |}""".stripMargin
  )

  /** `horizon/findFiles`: the files of one snapshot whose path contains `query`, the
    * snapshot named by any revision or none (the default branch's head), and the commit
    * that names.
    */
  val Files: PersistedQuery = PersistedQuery(
    "Files",
    """query Files($owner: String!, $name: String!, $revision: String, $query: String!,
      |  $first: Int) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      files(query: $query, first: $first)
      |    }
      |  }
      |}""".stripMargin
  )

  val all: List[PersistedQuery] =
    List(
      Viewer,
      NearestSnapshot,
      DocumentText,
      Tree,
      Trees,
      Definition,
      References,
      Implementations,
      Hover,
      SearchSymbols,
      SearchText,
      FileTexts,
      Files
    )
}
