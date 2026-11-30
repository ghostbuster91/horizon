package horizon.cli

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, Response, Status, Uri}
import weaver.SimpleIOSuite

import horizon.db.{SnapshotKind, Visibility}

object CliCommandsSuite extends SimpleIOSuite {

  private val validSha = "a" * 40

  pureTest("parses server role subcommands: api and worker") {
    val api    = CliCommands.command.parse(List("api"))
    val worker = CliCommands.command.parse(List("worker"))
    expect.all(api == Right(CliCommand.Api), worker == Right(CliCommand.Worker))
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
        "--clone-url",
        "https://ghe.example.com/acme/widgets.git",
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
        "--clone-url",
        "https://ghe.example.com/acme/widgets.git",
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
          opts.visibility == Visibility.Internal &&
          opts.toolName == "scip-java" &&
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
          "--clone-url",
          "https://ghe.example.com/acme/widgets.git",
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

  pureTest("--clone-url is optional for upload and repo register") {
    val upload = CliCommands.command.parse(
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
    val register = CliCommands.command.parse(List("repo", "register", "--repo", "acme/widgets"))
    expect(upload.exists {
      case CliCommand.Upload(opts) => opts.cloneUrl.isEmpty
      case _                       => false
    }) and expect(register.exists {
      case CliCommand.RegisterRepo(opts) => opts.cloneUrl.isEmpty
      case _                             => false
    })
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
        "build/index.scip",
        "--clone-url",
        "https://ghe.example.com/acme/service.git"
      ),
      env
    )
    expect(parsed.exists {
      case CliCommand.Upload(opts) =>
        opts.repo == RepoSlug("acme", "service") &&
        opts.commitSha == ("b" * 40) &&
        opts.token.contains("secret-token")
      case _ => false
    })
  }

  pureTest("rejects malformed repo slugs, abbreviated SHAs, and invalid clone URLs") {
    val badRepo = CliCommands.command.parse(
      List(
        "repo",
        "register",
        "--repo",
        "not-a-slug",
        "--clone-url",
        "https://ghe.example.com/a/b.git"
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
        "--clone-url",
        "https://ghe.example.com/acme/widgets.git",
        "--commit",
        "deadbeef",
        "--ref",
        "refs/heads/main"
      )
    )
    val badClone = CliCommands.command.parse(
      List(
        "repo",
        "register",
        "--repo",
        "acme/widgets",
        "--clone-url",
        "file:///etc/passwd"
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
        "--clone-url",
        "https://ghe.example.com/acme/core.git",
        "--default-branch",
        "master",
        "--visibility",
        "private"
      )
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
          opts.defaultBranch == "master" &&
          opts.visibility == Visibility.Private
        case _ => false
      },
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
}
