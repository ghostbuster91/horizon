package horizon.queries

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** A GraphQL document a client sends by hash (Apollo's persisted-query protocol): `hash`
  * is the lowercase hex SHA-256 of `text`, which is what `extensions.persistedQuery
  * .sha256Hash` carries and what the api's allowlist is keyed by.
  */
final case class PersistedQuery(operationName: String, text: String) {
  val hash: String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(text.getBytes(UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString
}

/** Every query `horizon lsp` sends (ADR 0010). They live here, in a module both `api` and
  * `lsp` depend on, so the api registers the exact text the editor hashes. An editor
  * therefore never spends the ad-hoc budget, and the api's test suite validates each
  * document against the schema, so a schema change that breaks one fails the build
  * rather than an installed editor.
  *
  * Changing the text of a query changes its hash: editors built before the change stop
  * matching it. Add a new query rather than editing one that has shipped.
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

  val all: List[PersistedQuery] =
    List(
      Viewer,
      NearestSnapshot,
      DocumentText,
      Tree,
      Definition,
      References,
      Implementations,
      Hover,
      SearchSymbols
    )

  /** The allowlist as the api's persisted-query store takes it: hash → document text. */
  val byHash: Map[String, String] = all.map(query => query.hash -> query.text).toMap
}
