package horizon.cli

import java.time.Instant

import cats.effect.{Clock, IO}
import cats.syntax.all.*
import ciris.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.auth.{GheRepositoryLookup, UploadTokenId, UploadTokenSummary, UploadTokens}
import horizon.db.{Codecs, DbConfig}
import horizon.ingest.MavenArtifact
import horizon.scip.RepoId

/** Database configuration for CLI admin commands (`repo register`, `token issue|list|revoke`),
  * matching the `HORIZON_DB_*` environment variables used by `WorkerConfig` and `ApiConfig`.
  */
object AdminDbConfig {

  def fromEnv: ConfigValue[Effect, DbConfig] =
    DbConfig.fromEnv(defaultMaxSessions = 1)
}

/** Postgres-backed admin operations for registering repositories and managing fallback
  * scoped upload tokens (spec §5).
  *
  * `registerRepo` exists because `createIndexUpload` intentionally checks upload-token
  * authorization *before* touching `repo` (preventing unauthorized callers from
  * modifying an existing repo's visibility), so a non-Actions repository must be
  * registered once before an operator issues a scoped token for it. It does not say how
  * visible the repository is: a new row is `private` until its first upload records what
  * GHE reports, and an existing row keeps its visibility (ADR 0018). Its default branch is
  * the operator's guess for a new row only: an existing row keeps its own, and the first
  * upload with the token records GHE's (ADR 0027).
  */
final class AdminSql private (session: Session[IO]) {

  def registerRepo(
      org: String,
      name: String,
      defaultBranch: String
  ): IO[RepoId] =
    if MavenArtifact.isMavenOrg(org.toLowerCase) then
      IO.raiseError(
        CliException(
          s"Cannot register Maven artifact repository '$org/$name': Maven artifacts are managed via approveArtifact."
        )
      )
    else if !GheRepositoryLookup.isValidSegment(org) || !GheRepositoryLookup.isValidSegment(name)
    then IO.raiseError(CliException(s"Invalid GHE repository name: '$org/$name'"))
    else session.unique(AdminStatements.upsertRepo)((org, name, defaultBranch))

  def findRepoId(org: String, name: String): IO[Option[RepoId]] =
    session.option(AdminStatements.findRepoId)((org, name))

  def issueToken(
      name: String,
      repos: List[RepoSlug],
      expiresIn: Option[scala.concurrent.duration.FiniteDuration]
  ): IO[(UploadTokenId, String)] =
    for {
      resolved <- repos.traverse { slug =>
                    findRepoId(slug.org, slug.name).map(slug -> _)
                  }
      missing = resolved.collect { case (slug, None) => slug.render }
      _      <-
        IO.raiseUnless(missing.isEmpty)(
          CliException(
            s"Unknown repositories: ${missing.mkString(", ")}. Register them first with `horizon repo register`."
          )
        )
      repoIds    = resolved.collect { case (_, Some(id)) => id }
      expiresAt <- expiresIn.traverse(d => Clock[IO].realTimeInstant.map(_.plusMillis(d.toMillis)))
      issued    <- UploadTokens.sql(session).issue(name, repoIds, expiresAt)
    } yield issued

  /** An artifact indexer's token (ADR 0037): bound to no repository. */
  def issueArtifactToken(
      name: String,
      expiresIn: Option[scala.concurrent.duration.FiniteDuration]
  ): IO[(UploadTokenId, String)] =
    expiresIn
      .traverse(d => Clock[IO].realTimeInstant.map(_.plusMillis(d.toMillis)))
      .flatMap(UploadTokens.sql(session).issueForArtifacts(name, _))

  def listTokens(): IO[List[UploadTokenSummary]] =
    UploadTokens.sql(session).list()

  def revokeToken(id: UploadTokenId): IO[Unit] =
    UploadTokens.sql(session).revoke(id)
}

object AdminSql {
  def sql(session: Session[IO]): AdminSql = new AdminSql(session)

  def formatTokenTable(tokens: List[UploadTokenSummary], now: Instant): String =
    if tokens.isEmpty then "No upload tokens found."
    else {
      val header = "ID\tNAME\tSTATUS\tREPOS\tCREATED_AT\tEXPIRES_AT"
      val rows   = tokens.map { token =>
        val status =
          if token.revokedAt.isDefined then "revoked"
          else if token.expiresAt.exists(_.isBefore(now)) then "expired"
          else "active"
        val repos =
          if token.scope == horizon.db.TokenScope.Artifacts then "(artifact indexer)"
          else if token.repos.isEmpty then "-"
          else token.repos.mkString(",")
        val expires = token.expiresAt.map(_.toString).getOrElse("never")
        s"${token.id.value}\t${token.name}\t$status\t$repos\t${token.createdAt}\t$expires"
      }
      (header :: rows).mkString("\n")
    }
}

private object AdminStatements {

  val upsertRepo: Query[(String, String, String), RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility)
          VALUES ($text, $text, $text, 'private')
          ON CONFLICT (lower(ghe_org), lower(ghe_name)) DO UPDATE
            SET default_branch = repo.default_branch
          RETURNING id""".query(Codecs.repoId)

  val findRepoId: Query[(String, String), RepoId] =
    sql"""SELECT id FROM repo
           WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
      .query(Codecs.repoId)
}
