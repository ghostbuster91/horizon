package horizon.cli

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import fs2.io.file.Path
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, Response, Status, Uri}
import scodec.bits.ByteVector
import weaver.SimpleIOSuite

import horizon.auth.{CipherKeyId, StoredCipherKey}
import horizon.db.SnapshotKind

object CliCommandsSuite extends SimpleIOSuite {

  private val validSha = "a" * 40

  pureTest("a ready job that ingested nothing says why; any other job has nothing to add") {
    val kept = IngestJobStatus("7", "READY", 0, 1, Some("not ingested: kept"))
    expect.all(
      kept.nothingIngested == Some("not ingested: kept"),
      // An earlier attempt's error on a job that then ingested, and a job still running.
      kept.copy(documentsIngested = 26).nothingIngested.isEmpty,
      kept.copy(status = "RUNNING").nothingIngested.isEmpty,
      kept.copy(lastError = None).nothingIngested.isEmpty
    )
  }

  pureTest("parses server role subcommands: api and worker") {
    val api    = CliCommands.command.parse(List("api"))
    val worker = CliCommands.command.parse(List("worker"))
    expect.all(api == Right(CliCommand.Api), worker == Right(CliCommand.Worker))
  }

  pureTest("parses indexer command and rejects the removed --scip-java-lib flag") {
    val env = Map(
      "HORIZON_URL"           -> "https://horizon.example.com",
      "HORIZON_INDEXER_TOKEN" -> "indexer-secret"
    )
    val defaults = CliCommands.command.parse(List("indexer"), env)
    val custom   = CliCommands.command.parse(
      List(
        "indexer",
        "--repository",
        "https://maven.internal.example/repo",
        "--scip-java",
        "/opt/bin/scip-java",
        "--once"
      ),
      env
    )
    val removedLib = CliCommands.command.parse(
      List("indexer", "--scip-java-lib", "/opt/lib"),
      env
    )
    expect.all(
      defaults.exists {
        case CliCommand.Indexer(opts) =>
          opts.token == "indexer-secret" &&
          opts.repositories.toList == List(ArtifactSource.MavenCentral) &&
          opts.scipJava.isEmpty &&
          !opts.once
        case _ => false
      },
      custom.exists {
        case CliCommand.Indexer(opts) =>
          opts.repositories.toList == List("https://maven.internal.example/repo") &&
          opts.scipJava.contains(fs2.io.file.Path("/opt/bin/scip-java")) &&
          opts.once
        case _ => false
      },
      removedLib.isLeft
    )
  }

  pureTest("parses session-key rotate, list and retire") {
    def parsed(args: String*): Either[com.monovore.decline.Help, CliCommand] =
      CliCommands.command.parse(args.toList)
    expect.all(
      parsed("session-key", "rotate") == Right(CliCommand.RotateSessionKey),
      parsed("session-key", "list") == Right(CliCommand.ListSessionKeys),
      parsed("session-key", "retire", "--id", "3") ==
        Right(CliCommand.RetireSessionKey(CipherKeyId(3))),
      parsed("session-key", "retire").isLeft
    )
  }

  pureTest("session-key list marks the primary, older keys and keys of another master") {
    val at                                            = Instant.parse("2026-12-01T10:00:00Z")
    def key(id: Int, master: String): StoredCipherKey =
      StoredCipherKey(CipherKeyId(id), master, ByteVector.fill(4)(1), at.plusSeconds(id.toLong))
    val table = SessionKeyCommands.formatTable(
      List(key(3, "aws-kms:alias/horizon"), key(2, "aws-kms:alias/horizon"), key(1, "local:ab")),
      master = "aws-kms:alias/horizon"
    )
    expect.all(
      table.linesIterator.toList == List(
        "ID\tSTATUS\tMASTER\tCREATED_AT",
        "3\tprimary\taws-kms:alias/horizon\t2026-12-01T10:00:03Z",
        "2\tactive\taws-kms:alias/horizon\t2026-12-01T10:00:02Z",
        "1\tother master\tlocal:ab\t2026-12-01T10:00:01Z"
      ),
      // Wrapped keys are not secret, but they are nobody's business either.
      !table.contains("01010101"),
      SessionKeyCommands.formatTable(Nil, "local:ab").startsWith("No session cipher keys")
    )
  }

  pureTest("parses upload command with defaults and infers release kind from refs/tags/") {
    val branch = CliCommands.command.parse(
      List(
        "upload",
        "--url",
        "https://horizon.example.com",
        "--index",
        "index.scip",
        "--repo",
        "acme/widgets",
        "--commit",
        validSha,
        "--ref",
        "refs/heads/main"
      )
    )
    val release = CliCommands.command.parse(
      List(
        "upload",
        "--url",
        "https://horizon.example.com",
        "--index",
        "index.scip",
        "--repo",
        "acme/widgets",
        "--commit",
        validSha,
        "--ref",
        "refs/tags/v1.2.3",
        "--wait",
        "--poll-interval",
        "5s",
        "--wait-timeout",
        "10m"
      )
    )
    expect.all(
      branch.exists {
        case CliCommand.Upload(opts) =>
          opts.repo == RepoSlug("acme", "widgets") &&
          opts.kind == SnapshotKind.BranchHead &&
          opts.gheToken.isEmpty &&
          !opts.waitForReady
        case _ => false
      },
      release.exists {
        case CliCommand.Upload(opts) =>
          opts.kind == SnapshotKind.Release &&
          opts.waitForReady &&
          opts.pollInterval == 5.seconds &&
          opts.waitTimeout == 10.minutes
        case _ => false
      }
    )
  }

  pureTest("upload takes --index once for each index of the job, with where it is rooted") {
    def parse(indexes: String*) =
      CliCommands.command.parse(
        List("upload", "--url", "https://horizon.example.com", "--repo", "acme/widgets") ++
          List("--ref", "refs/heads/main") ++ indexes.flatMap(List("--index", _))
      ) match {
        case Right(CliCommand.Upload(options)) => Right(options.indexes.toList)
        case Right(other)                      => Left(s"not an upload: $other")
        case Left(help)                        => Left(help.errors.mkString("; "))
      }
    expect.same(
      Right(List(IndexArgument(Path("index.scip"), None))),
      parse("index.scip")
    ) and
      expect.same(
        Right(
          List(
            IndexArgument(Path("index.scip"), None),
            IndexArgument(Path("native/index.scip"), Some(Path("native"))),
            IndexArgument(Path("/tmp/js.scip"), Some(Path("/work/repo/js")))
          )
        ),
        parse("index.scip", "native/index.scip=native", "/tmp/js.scip=/work/repo/js")
      ) and
      // An index is required, and an index is a file.
      expect(parse().isLeft) and
      expect(parse("=native").isLeft)
  }

  pureTest("an --index is split at its last `=`, and nothing after it is no directory") {
    expect.same(
      Right(IndexArgument(Path("build/date=1/index.scip"), None)),
      IndexArgument.parse("build/date=1/index.scip=")
    ) and
      expect.same(
        Right(IndexArgument(Path("build/date=1/index.scip"), Some(Path("module")))),
        IndexArgument.parse("build/date=1/index.scip=module")
      ) and
      expect(IndexArgument.parse("").isLeft)
  }

  pureTest("upload fills in source text by default, from --source-root when given") {
    def parse(extra: String*) =
      CliCommands.command.parse(
        List(
          "upload",
          "--url",
          "https://horizon.example.com",
          "--index",
          "index.scip",
          "--repo",
          "acme/widgets",
          "--commit",
          validSha,
          "--ref",
          "refs/heads/main"
        ) ++ extra
      )
    def options(parsed: Either[?, CliCommand]) =
      parsed.toOption.collect { case CliCommand.Upload(opts) => (opts.fillText, opts.sourceRoot) }
    expect.same(Some((true, None)), options(parse())) and
      expect.same(
        Some((true, Some(fs2.io.file.Path("/work/repo")))),
        options(parse("--source-root", "/work/repo"))
      ) and
      expect.same(Some((false, None)), options(parse("--no-fill-text")))
  }

  pureTest("upload takes a GHE token, and no visibility: GHE says that (ADR 0018)") {
    def parse(extra: String*) =
      CliCommands.command.parse(
        List(
          "upload",
          "--url",
          "https://horizon.example.com",
          "--index",
          "index.scip",
          "--repo",
          "acme/widgets",
          "--commit",
          validSha,
          "--ref",
          "refs/heads/main"
        ) ++ extra
      )
    val withGhe = parse("--ghe-token", "ghp_jenkins").toOption.collect {
      case CliCommand.Upload(opts) => opts.gheToken
    }
    val fromEnv = CliCommands.command
      .parse(
        List(
          "upload",
          "--url",
          "https://horizon.example.com",
          "--index",
          "index.scip",
          "--repo",
          "acme/widgets",
          "--commit",
          validSha,
          "--ref",
          "refs/heads/main"
        ),
        Map("HORIZON_GHE_TOKEN" -> "ghp_env")
      )
      .toOption
      .collect { case CliCommand.Upload(opts) => opts.gheToken }
    expect.all(
      withGhe == Some(Some("ghp_jenkins")),
      fromEnv == Some(Some("ghp_env")),
      parse("--visibility", "public").isLeft
    )
  }

  pureTest("upload command falls back to CI environment variables") {
    val env = Map(
      "HORIZON_URL"          -> "https://horizon.example.com",
      "GITHUB_REPOSITORY"    -> "acme/service",
      "GITHUB_SHA"           -> ("B" * 40),
      "GITHUB_REF"           -> "refs/heads/main",
      "HORIZON_UPLOAD_TOKEN" -> "secret-token"
    )
    val parsed = CliCommands.command.parse(
      List(
        "upload",
        "--index",
        "build/index.scip"
      ),
      env
    )
    expect(parsed.exists {
      case CliCommand.Upload(opts) =>
        opts.repo == RepoSlug("acme", "service") &&
        opts.jobCommit == Some("b" * 40) &&
        opts.commit.isEmpty &&
        opts.token.contains("secret-token")
      case _ => false
    })
  }

  pureTest("upload takes --commit only when given, and knows an Actions pull request's job") {
    def parsed(env: Map[String, String], args: String*) =
      CliCommands.command.parse(
        List("upload", "--index", "build/index.scip", "--ref", "refs/heads/main") ++ args,
        Map(
          "HORIZON_URL"       -> "https://horizon.example.com",
          "GITHUB_REPOSITORY" -> "acme/service"
        ) ++
          env
      ) match {
        case Right(CliCommand.Upload(opts)) =>
          Some((opts.commit, opts.jobCommit, opts.pullRequest, opts.eventPath.map(_.toString)))
        case _ => None
      }
    val payload                = Some("/runner/event.json")
    def actions(event: String) =
      Map(
        "GITHUB_SHA"        -> ("C" * 40),
        "GITHUB_EVENT_NAME" -> event,
        "GITHUB_EVENT_PATH" -> "/runner/event.json"
      )
    expect.all(
      // Jenkins, or someone's own machine: nothing but the checkout says which commit.
      parsed(Map.empty) == Some((None, None, false, None)),
      parsed(Map.empty, "--commit", validSha) == Some((Some(validSha), None, false, None)),
      parsed(actions("push")) == Some((None, Some("c" * 40), false, payload)),
      parsed(actions("pull_request")) == Some((None, Some("c" * 40), true, payload)),
      // Runs for the base branch's own commit: not a pull request's job in this sense.
      parsed(actions("pull_request_target")) == Some((None, Some("c" * 40), false, payload))
    )
  }

  pureTest("indexed takes upload's options without the index, and infers the kind the same way") {
    def parsed(env: Map[String, String], args: String*) =
      CliCommands.command.parse(
        "indexed" :: args.toList,
        Map("HORIZON_URL" -> "https://horizon.example.com") ++ env
      ) match {
        case Right(CliCommand.Indexed(opts)) => Some(opts)
        case _                               => None
      }
    // A sync repository's job, before it has checked anything out.
    val sync = parsed(
      Map(
        "GITHUB_REPOSITORY" -> "acme/sync",
        "GITHUB_REF"        -> "refs/heads/main",
        "GITHUB_SHA"        -> ("a" * 40),
        "GITHUB_EVENT_NAME" -> "schedule"
      ),
      "--repo",
      "acme/widgets",
      "--ref",
      "refs/tags/v1.2.3",
      "--commit",
      validSha
    )
    // A repository's own job: everything from the environment.
    val own = parsed(
      Map("GITHUB_REPOSITORY" -> "acme/widgets", "GITHUB_REF" -> "refs/heads/main")
    )
    expect.all(
      sync.map(o => (o.repo, o.ref, o.kind, o.commitSource.commit, o.commitSource.jobCommit)) ==
        Some(
          (
            RepoSlug("acme", "widgets"),
            "refs/tags/v1.2.3",
            SnapshotKind.Release,
            Some(validSha),
            Some("a" * 40)
          )
        ),
      own.map(o => (o.repo, o.ref, o.kind, o.commitSource.commit)) ==
        Some(
          (
            RepoSlug("acme", "widgets"),
            "refs/heads/main",
            SnapshotKind.BranchHead,
            None
          )
        ),
      // No index to name.
      parsed(
        Map("GITHUB_REPOSITORY" -> "acme/widgets", "GITHUB_REF" -> "refs/heads/main"),
        "--index",
        "x"
      ).isEmpty,
      parsed(
        Map("GITHUB_REPOSITORY" -> "acme/widgets", "GITHUB_REF" -> "refs/heads/main"),
        "--commit",
        "abc123"
      ).isEmpty
    )
  }

  pureTest("rejects malformed repo slugs, abbreviated SHAs, and the removed --clone-url") {
    val badRepo = CliCommands.command.parse(
      List(
        "repo",
        "register",
        "--repo",
        "not-a-slug"
      )
    )
    val badSha = CliCommands.command.parse(
      List(
        "upload",
        "--url",
        "https://horizon.example.com",
        "--index",
        "index.scip",
        "--repo",
        "acme/widgets",
        "--commit",
        "deadbeef",
        "--ref",
        "refs/heads/main"
      )
    )
    // Horizon clones nothing (ADR 0014), so the flag is gone rather than ignored.
    val badClone = CliCommands.command.parse(
      List(
        "repo",
        "register",
        "--repo",
        "acme/widgets",
        "--clone-url",
        "https://ghe.example.com/acme/widgets.git"
      )
    )
    expect.all(badRepo.isLeft, badSha.isLeft, badClone.isLeft)
  }

  pureTest("parses repo register and token issue|list|revoke commands") {
    val register = CliCommands.command.parse(
      List(
        "repo",
        "register",
        "--repo",
        "acme/core",
        "--default-branch",
        "master"
      )
    )
    val registerWithVisibility = CliCommands.command.parse(
      List("repo", "register", "--repo", "acme/core", "--visibility", "public")
    )
    val issue = CliCommands.command.parse(
      List(
        "token",
        "issue",
        "--name",
        "jenkins",
        "--repo",
        "acme/core",
        "--repo",
        "acme/app",
        "--expires-in",
        "30d"
      )
    )
    val list   = CliCommands.command.parse(List("token", "list"))
    val revoke = CliCommands.command.parse(List("token", "revoke", "--id", "42"))

    expect.all(
      register.exists {
        case CliCommand.RegisterRepo(opts) =>
          opts.repo == RepoSlug("acme", "core") &&
          opts.defaultBranch == "master"
        case _ => false
      },
      registerWithVisibility.isLeft,
      issue.exists {
        case CliCommand.IssueToken(opts) =>
          opts.name == "jenkins" &&
          opts.repos.toList == List(RepoSlug("acme", "core"), RepoSlug("acme", "app")) &&
          opts.expiresIn.contains(30.days)
        case _ => false
      },
      list == Right(CliCommand.ListTokens),
      revoke == Right(CliCommand.RevokeToken(horizon.auth.UploadTokenId(42L)))
    )
  }

  pureTest("UploadClient.graphqlEndpoint appends /api/graphql only for root URLs") {
    val root   = UploadClient.graphqlEndpoint(Uri.unsafeFromString("https://horizon.example.com"))
    val slash  = UploadClient.graphqlEndpoint(Uri.unsafeFromString("https://horizon.example.com/"))
    val custom =
      UploadClient.graphqlEndpoint(Uri.unsafeFromString("https://horizon.example.com/custom/gql"))
    expect.all(
      root.renderString == "https://horizon.example.com/api/graphql",
      slash.renderString == "https://horizon.example.com/api/graphql",
      custom.renderString == "https://horizon.example.com/custom/gql"
    )
  }

  test("ActionsOidcClient sends bearer request token with audience and parses value") {
    val mockClient = Client[IO] { request =>
      val hasAuth = request.headers
        .get[Authorization]
        .contains(
          Authorization(Credentials.Token(AuthScheme.Bearer, "actions-req-token"))
        )
      val hasAudience = request.uri.params.get("audience").contains("horizon")
      if hasAuth && hasAudience then
        Resource.pure(
          Response[IO](Status.Ok).withEntity("""{"value":"signed.oidc.jwt"}""")
        )
      else Resource.pure(Response[IO](Status.Unauthorized).withEntity("bad request"))
    }
    val oidc = ActionsOidcClient.instance(mockClient)
    for {
      ok <- oidc.fetchToken(
              Uri.unsafeFromString("https://actions.example.com/token?api-version=1"),
              "actions-req-token",
              "horizon"
            )
      bad <- oidc
               .fetchToken(
                 Uri.unsafeFromString("https://actions.example.com/token"),
                 "wrong-token",
                 "horizon"
               )
               .attempt
    } yield expect.all(ok == "signed.oidc.jwt", bad.isLeft)
  }

  private def mcp(words: String*) = CliCommands.command.parse("mcp" +: words, env = Map.empty)

  pureTest("indexed asks for a release mark with --packages or --release-version, not both") {
    val env = Map(
      "HORIZON_URL"       -> "https://horizon.example.com",
      "GITHUB_REPOSITORY" -> "acme/widgets",
      "GITHUB_REF"        -> "refs/heads/main"
    )
    def release(args: String*): Either[com.monovore.decline.Help, Option[ReleaseOption]] =
      CliCommands.command.parse("indexed" :: args.toList, env).map {
        case CliCommand.Indexed(options) => options.release
        case _                           => None
      }
    expect.all(
      release() == Right(None),
      // The default branch's job names the tag with --ref, its own ref being the branch.
      release("--ref", "refs/tags/v2.0.0", "--packages", "published.txt") ==
        Right(Some(ReleaseOption.Packages(fs2.io.file.Path("published.txt")))),
      release("--ref", "refs/tags/v2.0.0", "--release-version", "2.0.0") ==
        Right(Some(ReleaseOption.Version("2.0.0"))),
      release("--packages", "published.txt", "--release-version", "2.0.0").isLeft
    )
  }

  pureTest("upload takes --aliases more than once, and none by default") {
    def aliases(args: String*): Option[List[fs2.io.file.Path]] =
      CliCommands.command
        .parse(
          List(
            "upload",
            "--url",
            "https://horizon.example.com",
            "--index",
            "index.scip",
            "--repo",
            "acme/widgets",
            "--ref",
            "refs/heads/main"
          ) ++ args
        )
        .toOption
        .collect { case CliCommand.Upload(options) => options.aliasPaths }
    expect.all(
      aliases() == Some(Nil),
      aliases("--aliases", "a.txt", "--aliases", "b.txt") ==
        Some(List(fs2.io.file.Path("a.txt"), fs2.io.file.Path("b.txt")))
    )
  }

  pureTest("upload takes --all-packages-local, off by default, and never for a release") {
    def local(args: String*): Either[String, Boolean] =
      CliCommands.command
        .parse(
          List(
            "upload",
            "--url",
            "https://horizon.example.com",
            "--index",
            "index.scip",
            "--repo",
            "acme/widgets"
          ) ++ args
        )
        .left
        .map(_.toString)
        .flatMap {
          case CliCommand.Upload(options) => Right(options.allPackagesLocal)
          case other                      => Left(s"not an upload: $other")
        }
    expect.all(
      local("--ref", "refs/heads/main") == Right(false),
      local("--ref", "refs/heads/main", "--all-packages-local") == Right(true),
      local("--ref", "refs/pull/7/merge", "--all-packages-local") == Right(true),
      // A tag is a release, and so is a branch uploaded as one.
      local("--ref", "refs/tags/v1.0.0", "--all-packages-local").left
        .exists(_.contains("does not go with a release")),
      local("--ref", "refs/heads/main", "--kind", "release", "--all-packages-local").isLeft,
      local("--ref", "refs/tags/v1.0.0") == Right(false)
    )
  }

  pureTest("mcp with no tool is the server") {
    expect.same(Right(CliCommand.Mcp(None)), mcp())
  }

  pureTest("every MCP tool is a subcommand of mcp") {
    val tools = horizon.mcp.McpServer.tools(using horizon.mcp.tools.HorizonTools).toOption.get
    expect(tools.size >= 10) and
      forEach(tools)(tool =>
        expect(mcp(tool.name, "--help").left.exists(_.toString.contains(tool.name)), tool.name)
      )
  }

  pureTest("mcp <tool> shapes the tool's arguments: positionals, kebab-case flags, integers") {
    expect.same(
      Right(
        CliCommand.McpCall(
          Some(Uri.unsafeFromString("https://h")),
          "symbols_at",
          smithy4s.Document.obj(
            "repository" -> smithy4s.Document.fromString("acme/widgets"),
            "path"       -> smithy4s.Document.fromString("src/A.java"),
            "line"       -> smithy4s.Document.fromLong(12L),
            "endLine"    -> smithy4s.Document.fromLong(14L)
          ),
          None
        )
      ),
      mcp(
        "symbols_at",
        "acme/widgets",
        "src/A.java",
        "12",
        "--end-line",
        "14",
        "--url",
        "https://h"
      )
    )
  }

  pureTest("mcp <tool> with no required member takes its first one positionally, optionally") {
    val symbol = "semanticdb maven jdk 21 java/lang/String#"
    expect.same(
      Right(
        CliCommand.McpCall(
          None,
          "find_references",
          smithy4s.Document.obj("symbol" -> smithy4s.Document.fromString(symbol)),
          None
        )
      ),
      mcp("find_references", symbol)
    ) and
      expect.same(
        Right(CliCommand.McpCall(None, "list_repositories", smithy4s.Document.obj(), None)),
        mcp("list_repositories")
      )
  }

  pureTest("--jsonl is offered where the result holds one list, and names that list") {
    val tools = horizon.mcp.McpServer.tools(using horizon.mcp.tools.HorizonTools).toOption.get
    val lists = tools.map(tool => tool.name -> McpToolCommands.listMember(tool.outputSchema)).toMap
    expect.same(Some("files"), lists("read_files")) and
      expect.same(None, lists("find_references")) and
      expect.same(None, lists("read_file")) and
      expect.same(
        Right(
          CliCommand.McpCall(
            None,
            "find_files",
            smithy4s.Document.obj(
              "repository" -> smithy4s.Document.fromString("acme/widgets"),
              "query"      -> smithy4s.Document.fromString("Main")
            ),
            Some("paths")
          )
        ),
        mcp("find_files", "acme/widgets", "Main", "--jsonl")
      ) and
      expect(mcp("read_file", "acme/widgets", "A.java", "--jsonl").isLeft)
  }

  pureTest("--jsonl prints each element of the list as one line of compact JSON") {
    val output = smithy4s.Document.obj(
      "files" -> smithy4s.Document.array(
        smithy4s.Document.obj(
          "path"    -> smithy4s.Document.fromString("A.java"),
          "content" -> smithy4s.Document.fromString("     1\ta\n     2\tb")
        ),
        smithy4s.Document.obj("path" -> smithy4s.Document.fromString("B.java"))
      )
    )
    expect.same(
      List("""{"path":"A.java","content":"     1\ta\n     2\tb"}""", """{"path":"B.java"}"""),
      McpToolCommands.jsonLines(output, "files")
    )
  }

  pureTest("mcp <tool> rejects a malformed integer, naming the flag") {
    expect(
      mcp("find_references", "--at-line", "x").left.exists(_.toString.contains("--at-line"))
    )
  }
}
