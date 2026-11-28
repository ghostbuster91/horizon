package horizon.auth

import java.time.Instant

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.Codecs
import horizon.scip.RepoId

/** `upload_token`: spec §5's fallback for CI runners that cannot present a GHE Actions
  * OIDC token — a Horizon-issued secret, bound to an explicit repo set, with an expiry.
  * [[GheActionsOidc]] is the primary path for CI and has no table of its own; this one
  * exists purely for the runners that aren't GHE Actions.
  */
final class UploadTokens private (session: Session[IO]) {

  /** Returns the raw secret alongside the id — the one and only time it is ever
    * available. Storage keeps a lookup hash and an Argon2 hash of it, never the secret
    * itself, so losing this return value means issuing a new token, not recovering the
    * old one.
    */
  def issue(
      name: String,
      repoIds: List[RepoId],
      expiresAt: Option[Instant]
  ): IO[(UploadTokenId, String)] =
    // Deferred rather than checked eagerly: `require` throwing before any `IO` has been
    // constructed would escape as a bare exception for a caller whose very first
    // monadic step this is, instead of a normal failed `IO` — `IO.defer` is what makes
    // the check safe regardless of where in a chain this call sits.
    IO.defer {
      require(repoIds.nonEmpty, "an upload token bound to no repos can never authorize an upload")
      val distinctRepoIds = repoIds.distinct
      for {
        secret <- RandomTokens.bytes(32)
        salt   <- RandomTokens.bytes(Argon2Hasher.SaltBytes)
        hashed <- IO.blocking(Argon2Hasher.hash(secret, salt))
        lookup  = Sha256.of(secret)
        id     <- session.transaction.use { _ =>
                for {
                  id <- session.unique(UploadTokensStatements.insertToken)(
                          (name, lookup, hashed.salt, hashed.output, expiresAt)
                        )
                  _ <- distinctRepoIds.traverse_(repoId =>
                         session.execute(UploadTokensStatements.bindRepo)((id, repoId))
                       )
                } yield id
              }
      } yield (id, RandomTokens.encode(secret))
    }

  /** `None` covers an unknown token, a revoked or expired one, a secret that fails its
    * Argon2 check, and a token that exists but isn't bound to `repoId` — spec §5's
    * fail-closed posture again: an upload must not proceed on anything less than all of
    * these holding.
    */
  def verify(rawToken: String, repoId: RepoId): IO[Option[UploadTokenId]] =
    RandomTokens.decode(rawToken) match {
      case Left(_)       => IO.pure(None)
      case Right(secret) =>
        session.option(UploadTokensStatements.loadForVerify)(Sha256.of(secret)).flatMap {
          case None      => IO.pure(None)
          case Some(row) =>
            if !Argon2Hasher.verify(secret, Argon2Hasher.Hash(row.salt, row.hash)) then
              IO.pure(None)
            else
              session
                .option(UploadTokensStatements.repoBound)((row.id, repoId))
                .map(_.map(_ => row.id))
        }
    }

  /** Idempotent, same as [[UserSessions.revoke]]: revoking an already-revoked token is
    * not an error.
    */
  def revoke(id: UploadTokenId): IO[Unit] =
    session.execute(UploadTokensStatements.revoke)(id).void
}

object UploadTokens {
  def sql(session: Session[IO]): UploadTokens = new UploadTokens(session)
}

private final case class VerifyRow(id: UploadTokenId, salt: ByteVector, hash: ByteVector)

private object UploadTokensStatements {

  private val insertEncoder
      : Encoder[(String, ByteVector, ByteVector, ByteVector, Option[Instant])] =
    text *: AuthCodecs.byteVectorBytea *: AuthCodecs.byteVectorBytea *: AuthCodecs.byteVectorBytea *:
      Codecs.instant.opt

  val insertToken
      : Query[(String, ByteVector, ByteVector, ByteVector, Option[Instant]), UploadTokenId] =
    sql"""INSERT INTO upload_token (name, token_lookup, token_salt, token_hash, expires_at)
          VALUES ($insertEncoder) RETURNING id""".query(AuthCodecs.uploadTokenId)

  private val bindRepoEncoder: Encoder[(UploadTokenId, RepoId)] =
    AuthCodecs.uploadTokenId *: Codecs.repoId

  val bindRepo: Command[(UploadTokenId, RepoId)] =
    sql"""INSERT INTO upload_token_repo (upload_token_id, repo_id)
          VALUES ($bindRepoEncoder)""".command

  private val verifyRowDecoder: Decoder[VerifyRow] =
    (AuthCodecs.uploadTokenId *: AuthCodecs.byteVectorBytea *: AuthCodecs.byteVectorBytea).map {
      case (id, salt, hash) => VerifyRow(id, salt, hash)
    }

  val loadForVerify: Query[ByteVector, VerifyRow] =
    sql"""SELECT id, token_salt, token_hash FROM upload_token
           WHERE token_lookup = ${AuthCodecs.byteVectorBytea}
             AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > now())"""
      .query(verifyRowDecoder)

  val repoBound: Query[(UploadTokenId, RepoId), Int] =
    sql"""SELECT 1 FROM upload_token_repo
           WHERE upload_token_id = ${AuthCodecs.uploadTokenId} AND repo_id = ${Codecs.repoId}"""
      .query(int4)

  val revoke: Command[UploadTokenId] =
    sql"""UPDATE upload_token SET revoked_at = now()
          WHERE id = ${AuthCodecs.uploadTokenId} AND revoked_at IS NULL""".command
}
