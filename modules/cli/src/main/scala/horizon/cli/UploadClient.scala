package horizon.cli

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.{Clock, IO}
import fs2.io.file.{Files, Path}
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization, `Content-Length`}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Uri}

import horizon.db.SnapshotKind
import horizon.ingest.{PackageAlias, ReleaseClaim, ResolvedDependency}
import horizon.scip.index.ToolInfo

final case class UploadRequest(
    endpoint: Uri,
    bearerToken: String,
    indexPath: Path,
    org: String,
    name: String,
    defaultBranch: String,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    /** What made the index: the tool of each index merged into it (ADR 0049). */
    tools: Vector[ToolInfo],
    /** Sent only when set: an upload token's way for Horizon to ask GHE how visible the
      * repository is (ADR 0018).
      */
    gheToken: Option[String] = None,
    /** The build's resolved dependencies (ADR 0036). `None` sends none, and the snapshot
      * has no list; the argument is left out of the mutation then, so a server older than
      * it still takes the upload.
      */
    dependencies: Option[Vector[ResolvedDependency]] = None,
    /** The indexed files git does not track at the commit (ADR 0046). `None` is "not known",
      * and leaves the argument out of the mutation, as `dependencies` does.
      */
    untrackedPaths: Option[Vector[String]] = None,
    /** The package aliases and copies the build's files state (ADR 0051). Left out of the
      * mutation when there are none.
      */
    packageAliases: Vector[PackageAlias] = Vector.empty
)

/** `isIndexed`: the upload [[UploadRequest]] would make, less the index (ADR 0030). */
final case class IndexedRequest(
    endpoint: Uri,
    bearerToken: String,
    org: String,
    name: String,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    gheToken: Option[String] = None
)

/** `markRelease`: that the commit's snapshot be the release of the tag `ref` (ADR 0050). */
final case class MarkReleaseRequest(
    endpoint: Uri,
    bearerToken: String,
    org: String,
    name: String,
    commitSha: String,
    ref: String,
    claim: ReleaseClaim,
    gheToken: Option[String] = None
)

final case class CreatedUploadResponse(
    uploadId: String,
    presignedPutUrl: String,
    expiresAt: Instant
)

final case class IngestJobStatus(
    id: String,
    status: String,
    documentsIngested: Int,
    attempts: Int,
    lastError: Option[String]
) {
  def isTerminal: Boolean = status == "READY" || status == "FAILED"
  def isReady: Boolean    = status == "READY"
  def isFailed: Boolean   = status == "FAILED"

  /** Why a job is ready with nothing ingested: the commit already has a snapshot this
    * upload may not replace (ADR 0026), and the server says so where it reports errors.
    */
  def nothingIngested: Option[String] =
    lastError.filter(_ => isReady && documentsIngested == 0)
}

/** Client for Horizon's CI ingest control plane (spec §6):
  *
  *   1. `createIndexUpload` over GraphQL to obtain a presigned PUT URL.
  *   2. Direct streaming HTTP `PUT` of `index.scip` to object storage (never buffered
  *      in memory).
  *   3. `finalizeIndexUpload` over GraphQL to verify the uploaded size and enqueue an
  *      ingest job.
  *   4. Optional polling of `ingestJob(id)` until `READY` or `FAILED`.
  *
  * And, before any of it, `isIndexed`: whether that upload would find its snapshot already
  * there, so the build behind it can be skipped (ADR 0030).
  */
trait UploadClient[F[_]] {

  def upload(request: UploadRequest): F[IngestJobStatus]

  def isIndexed(request: IndexedRequest): F[Boolean]

  /** Whether the commit's snapshot is that tag's release once this returns. */
  def markRelease(request: MarkReleaseRequest): F[Boolean]

  def pollUntilDone(
      endpoint: Uri,
      bearerToken: String,
      jobId: String,
      interval: FiniteDuration,
      timeout: FiniteDuration,
      onPoll: IngestJobStatus => F[Unit]
  ): F[IngestJobStatus]
}

object UploadClient {

  /** Normalizes a base Horizon URL (`https://horizon.example.com`) to its GraphQL
    * endpoint (`/api/graphql`), leaving an explicit path untouched.
    */
  def graphqlEndpoint(base: Uri): Uri =
    if base.path.isEmpty || base.path == Uri.Path.Root then
      base.withPath(Uri.Path.unsafeFromString("/api/graphql"))
    else base

  def instance(client: Client[IO]): UploadClient[IO] =
    new Instance(client)

  private final case class GraphQLErrorItem(message: String)

  private given Decoder[GraphQLErrorItem] =
    Decoder.forProduct1("message")(GraphQLErrorItem.apply)

  private given Decoder[CreatedUploadResponse] =
    Decoder.forProduct3("uploadId", "presignedPutUrl", "expiresAt")(CreatedUploadResponse.apply)

  private given Decoder[IngestJobStatus] =
    Decoder.forProduct5("id", "status", "documentsIngested", "attempts", "lastError")(
      IngestJobStatus.apply
    )

  private val FinalizeMutation: String =
    """mutation FinalizeIndexUpload($uploadId: String!) {
      |  finalizeIndexUpload(uploadId: $uploadId) {
      |    id
      |    status
      |    documentsIngested
      |    attempts
      |    lastError
      |  }
      |}""".stripMargin

  private val PollJobQuery: String =
    """query IngestJob($id: String!) {
      |  ingestJob(id: $id) {
      |    id
      |    status
      |    documentsIngested
      |    attempts
      |    lastError
      |  }
      |}""".stripMargin

  private def kindEnum(kind: SnapshotKind): String =
    kind match {
      case SnapshotKind.BranchHead => "BRANCH_HEAD"
      case SnapshotKind.Release    => "RELEASE"
    }

  private def isIndexedQuery(kind: SnapshotKind): String =
    s"""query IsIndexed(
       |  $$owner: String!,
       |  $$name: String!,
       |  $$commitSha: String!,
       |  $$ref: String!,
       |  $$gheToken: String
       |) {
       |  isIndexed(input: {
       |    repo: { owner: $$owner, name: $$name },
       |    commitSha: $$commitSha,
       |    ref: $$ref,
       |    kind: ${kindEnum(kind)},
       |    gheToken: $$gheToken
       |  })
       |}""".stripMargin

  private val MarkReleaseMutation: String =
    """mutation MarkRelease(
      |  $owner: String!,
      |  $name: String!,
      |  $commitSha: String!,
      |  $ref: String!,
      |  $packages: [PublishedPackageInput!],
      |  $version: String,
      |  $gheToken: String
      |) {
      |  markRelease(input: {
      |    repo: { owner: $owner, name: $name },
      |    commitSha: $commitSha,
      |    ref: $ref,
      |    packages: $packages,
      |    version: $version,
      |    gheToken: $gheToken
      |  })
      |}""".stripMargin

  /** The optional arguments are declared only when sent, so that a server older than one of
    * them still takes an upload that does not send it.
    */
  private def createMutation(
      kind: SnapshotKind,
      withDependencies: Boolean,
      withUntrackedPaths: Boolean,
      withPackageAliases: Boolean
  ): String = {
    val optional = List(
      Option.when(withDependencies)(("dependencies", "[PackageInput!]")),
      Option.when(withUntrackedPaths)(("untrackedPaths", "[String!]")),
      Option.when(withPackageAliases)(("packageAliases", "[PackageAliasInput!]"))
    ).flatten
    val optionalVariables =
      optional.map((name, tpe) => s",\n  $$$name: $tpe").mkString
    val optionalFields =
      optional.map((name, _) => s",\n    $name: $$$name").mkString
    s"""mutation CreateIndexUpload(
       |  $$org: String!,
       |  $$name: String!,
       |  $$defaultBranch: String!,
       |  $$commitSha: String!,
       |  $$ref: String!,
       |  $$sizeBytes: Long!,
       |  $$tools: [ToolInput!],
       |  $$gheToken: String$optionalVariables
       |) {
       |  createIndexUpload(input: {
       |    repo: {
       |      org: $$org,
       |      name: $$name,
       |      defaultBranch: $$defaultBranch
       |    },
       |    commitSha: $$commitSha,
       |    ref: $$ref,
       |    kind: ${kindEnum(kind)},
       |    sizeBytes: $$sizeBytes,
       |    tools: $$tools,
       |    gheToken: $$gheToken$optionalFields
       |  }) {
       |    uploadId
       |    presignedPutUrl
       |    expiresAt
       |  }
       |}""".stripMargin
  }

  private final class Instance(client: Client[IO]) extends UploadClient[IO] {

    override def upload(request: UploadRequest): IO[IngestJobStatus] =
      for {
        exists <- Files[IO].isRegularFile(request.indexPath)
        _      <- IO.raiseUnless(exists)(
               CliException(
                 s"Index file does not exist or is not a regular file: ${request.indexPath}"
               )
             )
        sizeBytes <- Files[IO].size(request.indexPath)
        _         <- IO.raiseUnless(sizeBytes > 0L)(
               CliException(s"Index file is empty: ${request.indexPath}")
             )
        created <- createUpload(request, sizeBytes)
        putUri  <-
          IO.fromEither(
            Uri
              .fromString(created.presignedPutUrl)
              .left
              .map(err => CliException(s"Invalid presignedPutUrl from server: ${err.details}"))
          )
        _   <- putIndex(putUri, request.indexPath, sizeBytes)
        job <- finalizeUpload(request.endpoint, request.bearerToken, created.uploadId)
      } yield job

    override def isIndexed(request: IndexedRequest): IO[Boolean] =
      postGraphQL[Boolean](
        request.endpoint,
        request.bearerToken,
        isIndexedQuery(request.kind),
        Json.obj(
          "owner"     -> request.org.asJson,
          "name"      -> request.name.asJson,
          "commitSha" -> request.commitSha.asJson,
          "ref"       -> request.ref.asJson,
          "gheToken"  -> request.gheToken.asJson
        ),
        "isIndexed"
      )

    override def markRelease(request: MarkReleaseRequest): IO[Boolean] = {
      val (packages, version) = request.claim match {
        case ReleaseClaim.Packages(list) =>
          (
            Json.arr(list.map { (name, version) =>
              Json.obj("name" -> name.asJson, "version" -> version.asJson)
            }*),
            Json.Null
          )
        case ReleaseClaim.Version(version) => (Json.Null, version.asJson)
      }
      postGraphQL[Boolean](
        request.endpoint,
        request.bearerToken,
        MarkReleaseMutation,
        Json.obj(
          "owner"     -> request.org.asJson,
          "name"      -> request.name.asJson,
          "commitSha" -> request.commitSha.asJson,
          "ref"       -> request.ref.asJson,
          "packages"  -> packages,
          "version"   -> version,
          "gheToken"  -> request.gheToken.asJson
        ),
        "markRelease"
      )
    }

    override def pollUntilDone(
        endpoint: Uri,
        bearerToken: String,
        jobId: String,
        interval: FiniteDuration,
        timeout: FiniteDuration,
        onPoll: IngestJobStatus => IO[Unit]
    ): IO[IngestJobStatus] =
      Clock[IO].monotonic.flatMap { started =>
        val deadline                  = started + timeout
        def loop: IO[IngestJobStatus] =
          for {
            job <- fetchJob(endpoint, bearerToken, jobId)
            _   <- onPoll(job)
            res <-
              if job.isTerminal then IO.pure(job)
              else
                Clock[IO].monotonic.flatMap { now =>
                  if now >= deadline then
                    IO.raiseError(
                      CliException(
                        s"Timed out after $timeout waiting for ingest job $jobId (last status: ${job.status})"
                      )
                    )
                  else IO.sleep(interval) >> loop
                }
          } yield res

        loop
      }

    private def createUpload(request: UploadRequest, sizeBytes: Long): IO[CreatedUploadResponse] = {
      val variables = Json.obj(
        "org"           -> request.org.asJson,
        "name"          -> request.name.asJson,
        "defaultBranch" -> request.defaultBranch.asJson,
        "commitSha"     -> request.commitSha.asJson,
        "ref"           -> request.ref.asJson,
        "sizeBytes"     -> sizeBytes.asJson,
        "tools"         -> Json.arr(request.tools.map { tool =>
          Json.obj("name" -> tool.name.asJson, "version" -> tool.version.asJson)
        }*),
        "gheToken" -> request.gheToken.asJson
      )
      val dependencies = request.dependencies.map(list =>
        Json.arr(list.map { d =>
          Json.obj(
            "name"    -> d.name.asJson,
            "version" -> d.version.asJson,
            // The GraphQL enum's values are the wire names upper-cased.
            "scope" -> d.scope.map(_.wireName.toUpperCase).asJson
          )
        }*)
      )
      val aliases = Option.when(request.packageAliases.nonEmpty)(
        Json.arr(request.packageAliases.map { alias =>
          Json.obj(
            "name"         -> alias.name.asJson,
            "alias"        -> alias.alias.asJson,
            "version"      -> alias.versions.map(_._1).asJson,
            "aliasVersion" -> alias.versions.map(_._2).asJson
          )
        }*)
      )
      val optional = Json.fromFields(
        dependencies.map("dependencies" -> _).toList ++
          request.untrackedPaths.map(paths => "untrackedPaths" -> paths.asJson).toList ++
          aliases.map("packageAliases" -> _).toList
      )
      postGraphQL[CreatedUploadResponse](
        request.endpoint,
        request.bearerToken,
        createMutation(
          request.kind,
          dependencies.isDefined,
          request.untrackedPaths.isDefined,
          aliases.isDefined
        ),
        variables.deepMerge(optional),
        "createIndexUpload"
      )
    }

    private def putIndex(uri: Uri, indexPath: Path, sizeBytes: Long): IO[Unit] = {
      val body    = Files[IO].readAll(indexPath)
      val request = Request[IO](
        method = Method.PUT,
        uri = uri,
        headers = Headers(`Content-Length`(sizeBytes)),
        body = body
      )
      client.run(request).use { response =>
        if response.status.isSuccess then IO.unit
        else
          response.bodyText.compile.string.flatMap { msg =>
            IO.raiseError(
              CliException(
                s"Presigned upload PUT failed (${response.status.code}): ${msg.take(300)}"
              )
            )
          }
      }
    }

    private def finalizeUpload(
        endpoint: Uri,
        bearerToken: String,
        uploadId: String
    ): IO[IngestJobStatus] =
      postGraphQL[IngestJobStatus](
        endpoint,
        bearerToken,
        FinalizeMutation,
        Json.obj("uploadId" -> uploadId.asJson),
        "finalizeIndexUpload"
      )

    private def fetchJob(
        endpoint: Uri,
        bearerToken: String,
        jobId: String
    ): IO[IngestJobStatus] =
      postGraphQL[Option[IngestJobStatus]](
        endpoint,
        bearerToken,
        PollJobQuery,
        Json.obj("id" -> jobId.asJson),
        "ingestJob"
      ).flatMap {
        case Some(job) => IO.pure(job)
        case None      => IO.raiseError(CliException(s"Ingest job $jobId was not found or not visible"))
      }

    private def postGraphQL[A: Decoder](
        endpoint: Uri,
        bearerToken: String,
        query: String,
        variables: Json,
        field: String
    ): IO[A] = {
      val payload = Json.obj("query" -> query.asJson, "variables" -> variables)
      val request = Request[IO](
        method = Method.POST,
        uri = endpoint,
        headers = Headers(
          Authorization(Credentials.Token(AuthScheme.Bearer, bearerToken)),
          Accept(MediaType.application.json)
        )
      ).withEntity(payload)

      client.run(request).use { response =>
        if !response.status.isSuccess then
          response.bodyText.compile.string.flatMap { body =>
            IO.raiseError(
              CliException(s"GraphQL HTTP error (${response.status.code}): ${body.take(300)}")
            )
          }
        else
          response.asJson.flatMap { json =>
            val cursor = json.hcursor
            val errors =
              cursor
                .downField("errors")
                .as[List[GraphQLErrorItem]]
                .getOrElse(Nil)
                .map(_.message)
            if errors.nonEmpty then
              IO.raiseError(CliException(s"GraphQL error: ${errors.mkString("; ")}"))
            else
              IO.fromEither(
                cursor
                  .downField("data")
                  .downField(field)
                  .as[A]
                  .left
                  .map(err =>
                    CliException(s"Unexpected GraphQL response for $field: ${err.getMessage}")
                  )
              )
          }
      }
    }
  }
}
