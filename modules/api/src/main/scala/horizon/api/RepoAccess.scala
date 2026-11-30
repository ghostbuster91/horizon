package horizon.api

import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*
import skunk.{Encoder, Fragment}

import horizon.db.Visibility
import horizon.scip.RepoId

/** Which repositories one viewer may read (spec §5, ADR 0015): every `public` repository;
  * every `internal` one when [[internal]] holds, which is exactly when the viewer is a
  * signed-in human; and the `private` ones in [[privateRepos]] — the viewer's GHE grants,
  * intersected with the private repositories Horizon has (see `http/ViewerLayer`).
  * Anonymous callers and CI bearers get [[publicOnly]].
  *
  * Applied in SQL through [[visible]], counts included (spec §5 "filtering happens in SQL,
  * not after"). Part of every batched `DataSource` request, so a batch is never shared
  * between two viewers' access.
  */
final case class RepoAccess(internal: Boolean, privateRepos: Set[RepoId]) {

  def allows(repo: RepoId, visibility: Visibility): Boolean =
    visibility match {
      case Visibility.Public   => true
      case Visibility.Internal => internal
      case Visibility.Private  => privateRepos.contains(repo)
    }
}

object RepoAccess {

  /** Anonymous callers and CI bearers. */
  val publicOnly: RepoAccess = RepoAccess(internal = false, privateRepos = Set.empty)

  /** A signed-in human: GHE lets every member of the enterprise read its `internal`
    * repositories, whatever organization they are in, so signing in is the whole check.
    */
  def signedIn(privateRepos: Set[RepoId]): RepoAccess =
    RepoAccess(internal = true, privateRepos = privateRepos)

  private val internalAllowed: Encoder[RepoAccess] = bool.contramap(_.internal)

  private val privateIds: Encoder[RepoAccess] =
    _int8.contramap(access => Arr.fromFoldable(access.privateRepos.toList.map(_.value)))

  /** `alias` names a `repo` row in the enclosing statement. */
  def visible(alias: String): Fragment[RepoAccess] =
    sql"""(#$alias.visibility = 'public'
           OR (#$alias.visibility = 'internal' AND $internalAllowed)
           OR (#$alias.visibility = 'private' AND #$alias.id = ANY($privateIds)))"""
      .contramap[RepoAccess](access => (access, access))
}
