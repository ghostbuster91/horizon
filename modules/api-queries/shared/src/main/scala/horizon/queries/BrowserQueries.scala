package horizon.queries

/** Every query the browser extension sends (ADR 0035), registered by the api next to
  * [[LspQueries]] and checked against the schema by the same test, under the same rule: a
  * query that has shipped is never edited, a new one is added.
  *
  * A file view on GHE asks the editor's questions about a token, so `definition`, `hover`
  * and `references` are the editor's own queries. What only the page needs is every token
  * of the file at once, to know where a pointer is over something Horizon can answer.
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

  val all: List[PersistedQuery] =
    List(
      LspQueries.Viewer,
      Occurrences,
      LspQueries.Definition,
      LspQueries.Hover,
      LspQueries.References
    )
}
