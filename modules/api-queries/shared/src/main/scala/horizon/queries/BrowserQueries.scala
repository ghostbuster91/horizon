package horizon.queries

/** Every query the browser extension (ADR 0035) and Horizon's viewer (ADR 0047) send,
  * registered by the api next to [[LspQueries]] and checked against the schema by the same
  * test. A query is edited in place when what it asks changes (ADR 0053). Both clients
  * take their hashes from the api (ADR 0042), so an edit never leaves one without its
  * query; an installed extension still reads the answer as the query it was built with
  * shaped it, so a field it reads is not taken out from under it.
  *
  * A file view on GHE asks the editor's questions about a token, so `definition`, `hover`
  * and `references` were first the editor's own queries. What only the page needs is every
  * token of the file at once, to know where a pointer is over something Horizon can answer,
  * and, for a location, where it opens on the web: the `Web*` queries.
  */
object BrowserQueries {

  /** The file's occurrences at exactly the commit the page shows; `snapshot` is null when
    * that commit was not indexed, `document` when the file was not.
    */
  val Occurrences: PersistedQuery = PersistedQuery(
    "BrowserOccurrences",
    """query BrowserOccurrences($owner: String!, $name: String!, $revision: String!,
      |                         $path: String!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      document(path: $path) {
      |        occurrences { range { startLine startCharacter endLine endCharacter } }
      |      }
      |    }
      |  }
      |}""".stripMargin
  )

  /** A location with where it opens on the web (ADR 0047): `hostUrl` on its code host, when
    * that has a page for it, `horizonUrl` in Horizon's viewer, always.
    */
  private val WebLocationFields: String =
    """fragment WebLocationFields on Location {
      |  repoOwner
      |  repoName
      |  path
      |  commitSha
      |  range { startLine startCharacter endLine endCharacter }
      |  hostUrl
      |  horizonUrl
      |}""".stripMargin

  /** `Definition`, with where each one opens: GHE has no page for a generated source or a
    * Maven artifact's file, and the page must not send anyone to a 404.
    */
  val WebDefinition: PersistedQuery = PersistedQuery(
    "WebDefinition",
    s"""query WebDefinition($$owner: String!, $$name: String!, $$revision: String!,
       |                    $$path: String!, $$line: Int!, $$character: Int!) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      document(path: $$path) {
       |        definition(line: $$line, character: $$character) { ...WebLocationFields }
       |      }
       |    }
       |  }
       |}
       |$WebLocationFields""".stripMargin
  )

  /** `References`, with where each one opens, as [[WebDefinition]]. */
  val WebReferences: PersistedQuery = PersistedQuery(
    "WebReferences",
    s"""query WebReferences($$owner: String!, $$name: String!, $$revision: String!,
       |                    $$path: String!, $$line: Int!, $$character: Int!, $$first: Int,
       |                    $$after: String) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      document(path: $$path) {
       |        references(line: $$line, character: $$character, first: $$first, after: $$after) {
       |          totalCount
       |          nodes { ...WebLocationFields }
       |          pageInfo { hasNextPage endCursor }
       |        }
       |      }
       |    }
       |  }
       |}
       |$WebLocationFields""".stripMargin
  )

  /** Horizon's viewer (`/view`, ADR 0047): a file whole, its text and every token, and
    * whether its code host has it too.
    */
  val WebFile: PersistedQuery = PersistedQuery(
    "WebFile",
    """query WebFile($owner: String!, $name: String!, $revision: String!, $path: String!) {
      |  repository(owner: $owner, name: $name) {
      |    snapshot(revision: $revision) {
      |      commitSha
      |      ref
      |      document(path: $path) {
      |        language
      |        text
      |        tracked
      |        hostUrl
      |        occurrences { range { startLine startCharacter endLine endCharacter } }
      |      }
      |    }
      |  }
      |}""".stripMargin
  )

  /** The viewer's one question about a token: what it is and where it is defined. */
  val WebSymbolAt: PersistedQuery = PersistedQuery(
    "WebSymbolAt",
    s"""query WebSymbolAt($$owner: String!, $$name: String!, $$revision: String!,
       |                  $$path: String!, $$line: Int!, $$character: Int!) {
       |  repository(owner: $$owner, name: $$name) {
       |    snapshot(revision: $$revision) {
       |      document(path: $$path) {
       |        hover(line: $$line, character: $$character) {
       |          displayName signature documentation
       |        }
       |        definition(line: $$line, character: $$character) { ...WebLocationFields }
       |      }
       |    }
       |  }
       |}
       |$WebLocationFields""".stripMargin
  )

  val all: List[PersistedQuery] =
    List(
      LspQueries.Viewer,
      Occurrences,
      LspQueries.Definition,
      LspQueries.Hover,
      LspQueries.References,
      WebDefinition,
      WebReferences,
      WebFile,
      WebSymbolAt
    )
}
