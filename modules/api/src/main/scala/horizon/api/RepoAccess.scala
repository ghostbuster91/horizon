package horizon.api

import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*
import skunk.{Encoder, Fragment}

import horizon.db.Visibility
import horizon.scip.RepoId

/** Which repositories one viewer may read, as spec §5 splits it: every `public` and
  * `internal` repository, plus the `private` ones in [[privateRepos]] — the viewer's GHE
  * grants, intersected with the private repositories Horizon has (see
  * `http/ViewerLayer`). Anyone but a signed-in human gets no private repositories.
  *
  * Applied in SQL through [[visible]], counts included (spec §5 "filtering happens in SQL,
  * not after"). Part of every batched `DataSource` request, so a batch is never shared
  * between two viewers' access.
  */
final case class RepoAccess(privateRepos: Set[RepoId]) {

  def allows(repo: RepoId, visibility: Visibility): Boolean =
    visibility != Visibility.Private || privateRepos.contains(repo)
}

object RepoAccess {

  val publicOnly: RepoAccess = RepoAccess(Set.empty)

  private val privateIds: Encoder[RepoAccess] =
    _int8.contramap(access => Arr.fromFoldable(access.privateRepos.toList.map(_.value)))

  /** `alias` names a `repo` row in the enclosing statement. */
  def visible(alias: String): Fragment[RepoAccess] =
    sql"(#$alias.visibility <> 'private' OR #$alias.id = ANY($privateIds))"
}
