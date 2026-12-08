package horizon.cli

import cats.effect.std.Console
import cats.effect.{Clock, ExitCode, IO, Resource}
import cats.syntax.all.*
import com.monovore.decline.Opts
import com.monovore.decline.effect.CommandIOApp
import fs2.io.file.Path
import org.http4s.Uri
import org.http4s.ember.client.EmberClientBuilder

import horizon.api.http.GraphQLRoutes
import horizon.client.Credentials
import horizon.db.Sessions
import horizon.telemetry.{LogContext, Telemetry}

/** Unified binary entrypoint (spec §4, §5, §6):
  *
  *   - `horizon api` — starts the GraphQL/OAuth HTTP server role
  *   - `horizon worker` — starts the background ingest worker, reaper, and GC role
  *   - `horizon upload` — streams a SCIP index from CI directly to S3 via GraphQL handshake
  *   - `horizon indexed` — whether that upload's snapshot is already there (ADR 0030)
  *   - `horizon repo register` — registers a repository row in Postgres
  *   - `horizon token issue|list|revoke` — manages fallback scoped CI upload tokens
  *   - `horizon session-key rotate|list|retire` — the session cipher's data keys (ADR 0024)
  *   - `horizon login|logout` — an editor session via GHE's device flow (ADR 0010)
  *   - `horizon lsp` — the language server, on stdin/stdout (ADR 0010)
  *   - `horizon mcp` — the MCP server for coding agents, on stdin/stdout (ADR 0011)
  *   - `horizon mcp <tool>` — one call of an MCP tool, its result printed as JSON
  */
object Main
    extends CommandIOApp(
      name = "horizon",
      header = "Horizon cross-repository code intelligence CLI."
    ) {

  override def main: Opts[IO[ExitCode]] =
    CliCommands.opts.map(dispatch)

  private def dispatch(command: CliCommand): IO[ExitCode] =
    runCommand(command).handleErrorWith { error =>
      val detail = Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getName)
      Console[IO].errorln(s"error: $detail").as(ExitCode.Error)
    }

  private def runCommand(command: CliCommand): IO[ExitCode] = command match {
    case CliCommand.Api =>
      Telemetry
        .fromEnv("horizon-api", Option(runtime).map(_.metrics))
        .use(horizon.api.Main.serveWith)
    case CliCommand.Worker =>
      Telemetry
        .fromEnv("horizon-worker", Option(runtime).map(_.metrics))
        .use(horizon.ingest.Main.runWith)
    case CliCommand.Upload(options)                      => runUpload(options)
    case CliCommand.Indexed(options)                     => runIndexed(options)
    case CliCommand.RegisterRepo(opts)                   => runRegisterRepo(opts)
    case CliCommand.IssueToken(options)                  => runIssueToken(options)
    case CliCommand.IssueArtifactToken(name, expiresIn)  => runIssueArtifactToken(name, expiresIn)
    case CliCommand.Indexer(options)                     => runIndexer(options)
    case CliCommand.ListTokens                           => runListTokens
    case CliCommand.RevokeToken(id)                      => runRevokeToken(id)
    case CliCommand.RotateSessionKey                     => SessionKeyCommands.rotate
    case CliCommand.ListSessionKeys                      => SessionKeyCommands.list
    case CliCommand.RetireSessionKey(id)                 => SessionKeyCommands.retire(id)
    case CliCommand.Login(url)                           => EditorCommands.login(url)
    case CliCommand.Logout(url)                          => EditorCommands.logout(url)
    case CliCommand.Lsp(url)                             => EditorCommands.lsp(url)
    case CliCommand.Mcp(url)                             => EditorCommands.mcp(url)
    case CliCommand.McpCall(url, tool, arguments, jsonl) =>
      EditorCommands.mcpCall(url, tool, arguments, jsonl)
  }

  private def runUpload(options: UploadOptions): IO[ExitCode] =
    // GitHub's endpoints (the Actions OIDC token service included) can answer with more
    // than Ember's default 4 KiB of headers.
    EmberClientBuilder.default[IO].withMaxResponseHeaderSize(64 * 1024).build.use { httpClient =>
      val uploader = UploadClient.instance(httpClient)
      val endpoint = UploadClient.graphqlEndpoint(options.url)
      for {
        root      <- options.sourceRoot.fold(CheckoutSources.defaultRoot)(IO.pure)
        commitSha <- CheckoutCommit.forUpload(options, root)
        token     <- resolveUploadToken(
                   options.token,
                   options.url,
                   options.oidcAudience,
                   ActionsOidcClient.instance(httpClient)
                 )
        dependencies <- DependencyLists.read(options.dependencyPaths, root)
        _            <- Console[IO].errorln(DependencyLists.describe(dependencies))
        job          <- uploadable(options, root, commitSha).use { (indexPath, untracked) =>
                 IndexTool.declared(indexPath, options.toolName).flatMap { tool =>
                   uploader.upload(
                     UploadRequest(
                       endpoint = endpoint,
                       bearerToken = token,
                       indexPath = indexPath,
                       org = options.repo.org,
                       name = options.repo.name,
                       defaultBranch = options.defaultBranch,
                       commitSha = commitSha,
                       ref = options.ref,
                       kind = options.kind,
                       toolName = tool,
                       gheToken = options.gheToken,
                       dependencies = dependencies.map(_.dependencies),
                       untrackedPaths = untracked
                     )
                   )
                 }
               }
        _    <- Console[IO].println(s"Enqueued ingest job ${job.id} (status: ${job.status})")
        exit <-
          if !options.waitForReady then IO.pure(ExitCode.Success)
          else
            uploader
              .pollUntilDone(
                endpoint = endpoint,
                bearerToken = token,
                jobId = job.id,
                interval = options.pollInterval,
                timeout = options.waitTimeout,
                onPoll = status =>
                  Console[IO].println(
                    s"job ${status.id}: status=${status.status} documents=${status.documentsIngested} attempts=${status.attempts}"
                  )
              )
              .flatMap { finalStatus =>
                if finalStatus.isReady then
                  finalStatus.nothingIngested
                    .traverse_(note => Console[IO].errorln(s"Ingest job ${finalStatus.id}: $note"))
                    .as(ExitCode.Success)
                else
                  Console[IO]
                    .errorln(
                      s"Ingest job ${finalStatus.id} failed: ${finalStatus.lastError.getOrElse("unknown error")}"
                    )
                    .as(ExitCode.Error)
              }
      } yield exit
    }

  /** ADR 0030: whether the upload these options describe would find its snapshot already
    * there. Exit 0 if so, 1 if not; an error also exits 1, through `dispatch`, so a workflow
    * that builds unless this exits 0 builds when in doubt.
    */
  private def runIndexed(options: IndexedOptions): IO[ExitCode] =
    EmberClientBuilder.default[IO].withMaxResponseHeaderSize(64 * 1024).build.use { httpClient =>
      for {
        root      <- options.sourceRoot.fold(CheckoutSources.defaultRoot)(IO.pure)
        commitSha <- CheckoutCommit.of(options.commitSource, root)
        token     <- resolveUploadToken(
                   options.token,
                   options.url,
                   options.oidcAudience,
                   ActionsOidcClient.instance(httpClient)
                 )
        indexed <- UploadClient
                     .instance(httpClient)
                     .isIndexed(
                       IndexedRequest(
                         endpoint = UploadClient.graphqlEndpoint(options.url),
                         bearerToken = token,
                         org = options.repo.org,
                         name = options.repo.name,
                         commitSha = commitSha,
                         ref = options.ref,
                         kind = options.kind,
                         toolName = options.toolName,
                         gheToken = options.gheToken
                       )
                     )
        what  = s"${options.repo.render}@$commitSha (${options.ref}, ${options.kind.wireName})"
        exit <-
          if indexed then Console[IO].errorln(s"indexed: $what").as(ExitCode.Success)
          else Console[IO].errorln(s"not indexed: $what").as(ExitCode.Error)
      } yield exit
    }

  /** The index to send: filled in from the checkout (ADR 0014), with the commit's other
    * tracked files added (ADR 0033), unless `--no-fill-text`. The report goes to stderr,
    * where CI logs keep it next to the upload's own output.
    *
    * Next to it, the indexed files git does not track (ADR 0046), which the fill asks git
    * for: `None` without a fill, which is "not known", not "none".
    */
  private def uploadable(
      options: UploadOptions,
      root: Path,
      commit: String
  ): Resource[IO, (Path, Option[Vector[String]])] =
    if !options.fillText then Resource.pure((options.indexPath, None))
    else
      for {
        sources        <- Resource.eval(CheckoutSources.instance(root, commit))
        filled         <- IndexFill.filled(options.indexPath, sources)
        (path, summary) = filled
        _              <- Resource.eval(IndexFill.describe(summary).traverse_(Console[IO].errorln(_)))
      } yield (path, summary.untracked)

  private def resolveUploadToken(
      explicit: Option[String],
      url: Uri,
      oidcAudience: String,
      oidcClient: ActionsOidcClient[IO]
  ): IO[String] =
    explicit match {
      case Some(explicit) => IO.pure(explicit)
      case None           =>
        for {
          reqUrl <- IO(sys.env.get("ACTIONS_ID_TOKEN_REQUEST_URL"))
          reqTok <- IO(sys.env.get("ACTIONS_ID_TOKEN_REQUEST_TOKEN"))
          token  <- (reqUrl, reqTok) match {
                     case (Some(rawUrl), Some(requestToken)) =>
                       IO.fromEither(
                         Uri
                           .fromString(rawUrl)
                           .left
                           .map(err =>
                             CliException(s"Invalid ACTIONS_ID_TOKEN_REQUEST_URL: ${err.details}")
                           )
                       ).flatMap(uri => oidcClient.fetchToken(uri, requestToken, oidcAudience))
                     case _ => loginSession(url)
                   }
        } yield token
    }

  /** A manual upload's credential: the session `horizon login` stored for this Horizon,
    * under its base URL even when `--url` names the GraphQL endpoint. Horizon lets it
    * upload only for repositories GHE lets its owner push to (ADR 0018).
    */
  private def loginSession(url: Uri): IO[String] = {
    val asGiven  = Credentials.normalize(url.renderString)
    val baseUrls = List(asGiven, asGiven.stripSuffix(s"/${GraphQLRoutes.DefaultApiPath}")).distinct
    Credentials.default.flatMap(_.all).flatMap { saved =>
      baseUrls.collectFirstSome(saved.get) match {
        case Some(session) => IO.pure(session)
        case None          =>
          IO.raiseError(
            CliException(
              "No upload credentials found. Pass --token / HORIZON_UPLOAD_TOKEN, run inside " +
                s"GitHub Actions with `id-token: write`, or run `horizon login --url ${baseUrls.last}`."
            )
          )
      }
    }
  }

  private def runRegisterRepo(options: RegisterRepoOptions): IO[ExitCode] =
    for {
      dbConfig <- AdminDbConfig.fromEnv.load[IO]
      repoId   <- Sessions.single(dbConfig).use { session =>
                  AdminSql
                    .sql(session)
                    .registerRepo(
                      options.repo.org,
                      options.repo.name,
                      options.defaultBranch
                    )
                }
      _ <- Console[IO].println(s"Registered ${options.repo.render} (repo_id=${repoId.value})")
    } yield ExitCode.Success

  private def runIssueToken(options: IssueTokenOptions): IO[ExitCode] =
    for {
      dbConfig <- AdminDbConfig.fromEnv.load[IO]
      issued   <- Sessions.single(dbConfig).use { session =>
                  AdminSql
                    .sql(session)
                    .issueToken(options.name, options.repos.toList, options.expiresIn)
                }
      (id, secret) = issued
      _           <- Console[IO].println(s"Issued upload token id=${id.value} name=${options.name}")
      _           <- Console[IO].println(s"HORIZON_UPLOAD_TOKEN=$secret")
      _           <- Console[IO].errorln(
             "Store this token securely now — it is hashed at rest and cannot be recovered later."
           )
    } yield ExitCode.Success

  private def runIssueArtifactToken(
      name: String,
      expiresIn: Option[scala.concurrent.duration.FiniteDuration]
  ): IO[ExitCode] =
    for {
      dbConfig <- AdminDbConfig.fromEnv.load[IO]
      issued   <- Sessions.single(dbConfig).use { session =>
                  AdminSql.sql(session).issueArtifactToken(name, expiresIn)
                }
      (id, secret) = issued
      _           <- Console[IO].println(s"Issued artifact indexer token id=${id.value} name=$name")
      _           <- Console[IO].println(s"HORIZON_INDEXER_TOKEN=$secret")
      _           <- Console[IO].errorln(
             "Store this token securely now — it is hashed at rest and cannot be recovered later."
           )
    } yield ExitCode.Success

  /** The artifact indexer role (ADR 0037). It finds scip-java and a JDK before it asks for
    * work, so that one that cannot index says so here and takes no job.
    *
    * Traced and measured like the other two roles (ADR 0032): `HORIZON_OTEL_ENABLED=true`
    * starts the SDK, which is released after the HTTP client, so that the last job's spans
    * are exported before the process exits.
    */
  private def runIndexer(options: IndexerOptions): IO[ExitCode] =
    (
      Telemetry.fromEnv("horizon-indexer", Option(runtime).map(_.metrics)),
      EmberClientBuilder.default[IO].withMaxResponseHeaderSize(64 * 1024).build
    ).tupled.use { (telemetry, httpClient) =>
      for {
        tools   <- ArtifactIndexBuilder.locate(options.scipJava, sys.env)
        context <- LogContext.instance(telemetry.tracer)
        metrics <- ArtifactMetrics.instance(telemetry.meter)
        indexer  = ArtifactIndexer.instance(
                    ArtifactIndexerApi.instance(
                      httpClient,
                      UploadClient.graphqlEndpoint(options.url),
                      options.token,
                      telemetry.tracer
                    ),
                    ArtifactSource.coursier(options.repositories.toList),
                    ArtifactIndexBuilder.instance(tools, options.buildTimeout),
                    context,
                    telemetry.tracer,
                    metrics
                  )
        _ <- Console[IO].println(
               s"artifact indexer: scip-java at ${tools.scipJava}, JDK at ${tools.javaHome}, " +
                 s"fetching from ${options.repositories.toList.mkString(", ")}"
             )
        exit <-
          if options.once then
            indexer.drain
              .flatMap(taken => Console[IO].println(s"$taken job(s) taken"))
              .as(ExitCode.Success)
          else indexer.forever(options.pollInterval)
      } yield exit
    }

  private val runListTokens: IO[ExitCode] =
    for {
      dbConfig <- AdminDbConfig.fromEnv.load[IO]
      tokens   <- Sessions.single(dbConfig).use(session => AdminSql.sql(session).listTokens())
      now      <- Clock[IO].realTimeInstant
      _        <- Console[IO].println(AdminSql.formatTokenTable(tokens, now))
    } yield ExitCode.Success

  private def runRevokeToken(id: horizon.auth.UploadTokenId): IO[ExitCode] =
    for {
      dbConfig <- AdminDbConfig.fromEnv.load[IO]
      _        <- Sessions.single(dbConfig).use(session => AdminSql.sql(session).revokeToken(id))
      _        <- Console[IO].println(s"Revoked upload token id=${id.value}")
    } yield ExitCode.Success
}
