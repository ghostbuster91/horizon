package horizon.cli

import cats.effect.std.Console
import cats.effect.{Clock, ExitCode, IO, Resource}
import cats.syntax.all.*
import com.monovore.decline.Opts
import com.monovore.decline.effect.CommandIOApp
import fs2.io.file.Path
import org.http4s.Uri
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder

import horizon.api.http.GraphQLRoutes
import horizon.client.Credentials
import horizon.db.Sessions
import horizon.scip.index.ToolInfo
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
    EmberClientBuilder
      .default[IO]
      .withMaxResponseHeaderSize(64 * 1024)
      .build
      .use(upload(options, _))

  /** `horizon upload`, over `httpClient`: everything the command does but build its client,
    * so that a test runs the command itself against an api of its own. Every request it
    * makes goes through that client: the Actions OIDC token service, GraphQL, and the
    * presigned PUT.
    */
  private[cli] def upload(options: UploadOptions, httpClient: Client[IO]): IO[ExitCode] = {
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
      aliasRoots   <- PackageAliasFiles.directories(options.dependencyPaths, root)
      aliases      <- PackageAliasFiles.read(options.aliasPaths, aliasRoots)
      _            <- PackageAliasFiles.describe(aliases).traverse_(Console[IO].errorln(_))
      job          <- uploadable(options, root, commitSha).use { index =>
               uploader.upload(
                 UploadRequest(
                   endpoint = endpoint,
                   bearerToken = token,
                   indexPath = index.path,
                   org = options.repo.org,
                   name = options.repo.name,
                   defaultBranch = options.defaultBranch,
                   commitSha = commitSha,
                   ref = options.ref,
                   kind = options.kind,
                   tools = index.tools.map(ToolInfo.apply),
                   gheToken = options.gheToken,
                   // Neither list names a package that was made local (ADR 0053): it is
                   // no longer a package, so nothing depends on it and it has no alias.
                   dependencies = dependencies.map(
                     _.dependencies.filterNot(d => index.localPackages((d.name, d.version)))
                   ),
                   untrackedPaths = index.untrackedPaths,
                   packageAliases = aliases.aliases.filterNot(alias =>
                     index.localNames(alias.name) || index.localNames(alias.alias)
                   )
                 )
               )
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
    *
    * With `--packages` or `--release-version` it asks `markRelease` instead (ADR 0050): the
    * same exit codes, for "the commit's snapshot is that release".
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
        uploader = UploadClient.instance(httpClient)
        endpoint = UploadClient.graphqlEndpoint(options.url)
        what     = s"${options.repo.render}@$commitSha (${options.ref}, ${options.kind.wireName})"
        exit    <- options.release match {
                  case None =>
                    uploader
                      .isIndexed(
                        IndexedRequest(
                          endpoint = endpoint,
                          bearerToken = token,
                          org = options.repo.org,
                          name = options.repo.name,
                          commitSha = commitSha,
                          ref = options.ref,
                          kind = options.kind,
                          gheToken = options.gheToken
                        )
                      )
                      .flatMap {
                        case true  => Console[IO].errorln(s"indexed: $what").as(ExitCode.Success)
                        case false => Console[IO].errorln(s"not indexed: $what").as(ExitCode.Error)
                      }
                  // ADR 0050: the commit's branch snapshot, marked as the tag's release.
                  case Some(release) =>
                    ReleasePackages
                      .claim(release)
                      .flatMap(claim =>
                        uploader.markRelease(
                          MarkReleaseRequest(
                            endpoint = endpoint,
                            bearerToken = token,
                            org = options.repo.org,
                            name = options.repo.name,
                            commitSha = commitSha,
                            ref = options.ref,
                            claim = claim,
                            gheToken = options.gheToken
                          )
                        )
                      )
                      .flatMap {
                        case true =>
                          Console[IO].errorln(s"release marked: $what").as(ExitCode.Success)
                        case false =>
                          Console[IO]
                            .errorln(
                              s"not marked: $what. The commit has no branch snapshot that " +
                                "provides those packages at those versions; a tag's job " +
                                "builds and uploads the release."
                            )
                            .as(ExitCode.Error)
                      }
                }
      } yield exit
    }

  /** What `horizon upload` sends.
    *
    * `untrackedPaths` is the indexed files git does not track (ADR 0046), which the fill
    * asks git for: `None` without a fill, which is "not known", not "none". `tools` is the
    * tool of each `--index`, as `(name, version)`, in the order given and each once (ADR
    * 0049). `localPackages` is what `--all-packages-local` made local, as `(name,
    * version)` (ADR 0053).
    */
  private final case class Uploadable(
      path: Path,
      untrackedPaths: Option[Vector[String]],
      tools: Vector[(String, String)],
      localPackages: Set[(String, String)] = Set.empty
  ) {
    def localNames: Set[String] = localPackages.map(_._1)
  }

  /** The index to send: the job's indexes as one, each rebased onto the source root (ADR
    * 0049), filled in from the checkout (ADR 0014), with the commit's other tracked files
    * added (ADR 0033). The report goes to stderr, where CI logs keep it next to the
    * upload's own output.
    *
    * `--no-fill-text` reads nothing from the checkout. One index is then uploaded as its
    * indexer wrote it, byte for byte, unless it was given a directory (`--index
    * <file>=<directory>`), which asks for its paths to be rewritten. Several are still
    * merged and rebased, since an upload is one index, and only their text and the other
    * tracked files are left out. `--all-packages-local` always rewrites the index (ADR
    * 0053), with or without its text.
    *
    * Any index that is missing, unreadable or refused fails here, before anything is sent
    * (ADR 0049 decision 5).
    */
  private def uploadable(
      options: UploadOptions,
      root: Path,
      commit: String
  ): Resource[IO, Uploadable] =
    if !options.fillText && !options.allPackagesLocal && options.indexes.tail.isEmpty &&
      options.indexes.head.root.isEmpty
    then
      Resource
        .eval(IndexFill.tools(options.indexes))
        .map(Uploadable(options.indexes.head.path, None, _))
    else
      for {
        checkout <- Resource.eval(CheckoutSources.instance(root, commit))
        merged   <- IndexFill.merged(
                    options.indexes,
                    if options.fillText then checkout else checkout.withoutText,
                    options.allPackagesLocal
                  )
        _ <- Resource.eval(
               IO.whenA(options.fillText)(
                 IndexFill.describe(merged.summary).traverse_(Console[IO].errorln(_))
               )
             )
        _ <- Resource.eval(
               IO.whenA(options.allPackagesLocal)(
                 IndexFill.describeLocal(merged.localPackages).traverse_(Console[IO].errorln(_))
               )
             )
      } yield Uploadable(
        merged.path,
        merged.summary.untracked,
        merged.tools,
        merged.localPackages.toSet
      )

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
