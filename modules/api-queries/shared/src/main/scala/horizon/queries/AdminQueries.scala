package horizon.queries

/** Every query the admin panel sends (ADR 0041), registered by the api next to
  * [[LspQueries]] and checked against the schema by the same test. A query is edited in
  * place when what it asks changes (ADR 0053); the panel takes its hashes from the api it
  * is served by (ADR 0042), so the two never disagree.
  *
  * Each is refused to anyone but an admin by its resolver (ADR 0037), not by being here:
  * being persisted only spares the panel the ad-hoc rate limit.
  */
object AdminQueries {

  /** The libraries indexed code uses and nothing provides, most used first. */
  val UnindexedArtifacts: PersistedQuery = PersistedQuery(
    "AdminUnindexedArtifacts",
    """query AdminUnindexedArtifacts($query: String, $first: Int) {
      |  unindexedArtifacts(query: $query, first: $first) {
      |    groupId
      |    artifactId
      |    approved
      |    approvedBy
      |    consumerRepos
      |    versions { version consumerRepos state detail }
      |  }
      |}""".stripMargin
  )

  val ApprovedArtifacts: PersistedQuery = PersistedQuery(
    "AdminApprovedArtifacts",
    """query AdminApprovedArtifacts {
      |  approvedArtifacts { groupId artifactId approvedBy approvedAt }
      |}""".stripMargin
  )

  /** [[UnindexedArtifacts]], with the name each artifact shares with the library's other
    * builds (ADR 0052), which the panel shows as one line.
    */
  val UnindexedLibraries: PersistedQuery = PersistedQuery(
    "AdminUnindexedLibraries",
    """query AdminUnindexedLibraries($query: String, $first: Int) {
      |  unindexedArtifacts(query: $query, first: $first) {
      |    groupId
      |    artifactId
      |    baseArtifactId
      |    approved
      |    approvedBy
      |    consumerRepos
      |    versions { version consumerRepos state detail }
      |  }
      |}""".stripMargin
  )

  /** [[ApprovedArtifacts]], likewise. */
  val ApprovedLibraries: PersistedQuery = PersistedQuery(
    "AdminApprovedLibraries",
    """query AdminApprovedLibraries {
      |  approvedArtifacts { groupId artifactId baseArtifactId approvedBy approvedAt }
      |}""".stripMargin
  )

  val ApproveArtifact: PersistedQuery = PersistedQuery(
    "AdminApproveArtifact",
    """mutation AdminApproveArtifact($groupId: String!, $artifactId: String!) {
      |  approveArtifact(groupId: $groupId, artifactId: $artifactId)
      |}""".stripMargin
  )

  val RevokeArtifactApproval: PersistedQuery = PersistedQuery(
    "AdminRevokeArtifactApproval",
    """mutation AdminRevokeArtifactApproval($groupId: String!, $artifactId: String!) {
      |  revokeArtifactApproval(groupId: $groupId, artifactId: $artifactId)
      |}""".stripMargin
  )

  val RetryArtifactIndex: PersistedQuery = PersistedQuery(
    "AdminRetryArtifactIndex",
    """mutation AdminRetryArtifactIndex($groupId: String!, $artifactId: String!,
      |                                 $version: String!) {
      |  retryArtifactIndex(groupId: $groupId, artifactId: $artifactId, version: $version)
      |}""".stripMargin
  )

  val all: List[PersistedQuery] =
    List(
      LspQueries.Viewer,
      UnindexedArtifacts,
      ApprovedArtifacts,
      UnindexedLibraries,
      ApprovedLibraries,
      ApproveArtifact,
      RevokeArtifactApproval,
      RetryArtifactIndex
    )
}
