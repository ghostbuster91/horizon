package horizon.cli

import java.time.Instant

import cats.effect.{Clock, IO}
import cats.syntax.all.*
import ciris.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.auth.{UploadTokenId, UploadTokenSummary, UploadTokens}
import horizon.db.{Codecs, DbConfig, Visibility}
import horizon.scip.RepoId

/** Database configuration for CLI admin commands (`repo register`, `token issue|list|revoke`),
  * matching the `HORIZON_DB_*` environment variables used by `WorkerConfig` and `ApiConfig`.
  */
object AdminDbConfig {

  def fromEnv: ConfigValue[Effect, DbConfig] =
    (
      env("HORIZON_DB_HOST").default("localhost"),
      env("HORIZON_DB_PORT").as[Int].default(5432),
      env("HORIZON_DB_NAME").default("horizon"),
      env("HORIZON_DB_USER").default("horizon"),
      env("HORIZON_DB_PASSWORD").secret.option.map(_.map(_.value)),
      ConfigValue.default(1)
    ).parMapN(DbConfig.apply)
}

/** Postgres-backed admin operations for registering repositories and managing fallback
  * scoped upload tokens (spec §5).
  *
  * `registerRepo` exists because `createIndexUpload` intentionally checks upload-token
  * authorization *before* touching `repo` (preventing unauthorized callers from
  * modifying an existing repo's visibility), so a non-Actions repository must be
  * registered once before an operator issues a scoped token for it.
  */
final class AdminSql private (session: Session[IO]) {

  def registerRepo(
      org: String,
      name: String,
      cloneUrl: Option[String],
      defaultBranch: String,
      visibility: Visibility
  ): IO[RepoId] =
    session.unique(AdminStatements.upsertRepo)((org, name, cloneUrl, defaultBranch, visibility))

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
        val repos   = if token.repos.isEmpty then "-" else token.repos.mkString(",")
        val expires = token.expiresAt.map(_.toString).getOrElse("never")
        s"${token.id.value}\t${token.name}\t$status\t$repos\t${token.createdAt}\t$expires"
      }
      (header :: rows).mkString("\n")
    }
}

private object AdminStatements {

  private val upsertEncoder: Encoder[(String, String, Option[String], String, Visibility)] =
    text *: text *: text.opt *: text *: Codecs.visibility

  val upsertRepo: Query[(String, String, Option[String], String, Visibility), RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, clone_url, default_branch, visibility)
          VALUES ($upsertEncoder)
          ON CONFLICT (lower(ghe_org), lower(ghe_name)) DO UPDATE
            SET clone_url = COALESCE(EXCLUDED.clone_url, repo.clone_url),
                default_branch = EXCLUDED.default_branch,
                visibility = EXCLUDED.visibility
          RETURNING id""".query(Codecs.repoId)

  val findRepoId: Query[(String, String), RepoId] =
    sql"""SELECT id FROM repo
           WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
      .query(Codecs.repoId)
}
