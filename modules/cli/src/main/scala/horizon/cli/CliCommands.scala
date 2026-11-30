package horizon.cli

import scala.concurrent.duration.*

import cats.data.{NonEmptyList, Validated, ValidatedNel}
import cats.syntax.all.*
import com.monovore.decline.{Argument, Command, Opts}
import fs2.io.file.Path
import org.http4s.Uri

import horizon.auth.UploadTokenId
import horizon.db.{SnapshotKind, Visibility}

final case class RepoSlug(org: String, name: String) {
  def render: String = s"$org/$name"
}

object RepoSlug {

  def parse(raw: String): Either[String, RepoSlug] =
    raw.split('/').toList match {
      case org :: name :: Nil if org.nonEmpty && name.nonEmpty => Right(RepoSlug(org, name))
      case _                                                   => Left(s"Repository must be in 'org/name' format, got: '$raw'")
    }
}

enum CliCommand {
  case Api
  case Worker
  case Upload(options: UploadOptions)
  case RegisterRepo(options: RegisterRepoOptions)
  case IssueToken(options: IssueTokenOptions)
  case ListTokens
  case RevokeToken(id: UploadTokenId)
  case Login(url: Uri)
  case Logout(url: Uri)
  case Lsp(url: Option[Uri])
  case Mcp(url: Option[Uri])
}

final case class UploadOptions(
    url: Uri,
    indexPath: Path,
    repo: RepoSlug,
    cloneUrl: Option[String],
    defaultBranch: String,
    visibility: Visibility,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    toolName: String,
    token: Option[String],
    oidcAudience: String,
    waitForReady: Boolean,
    pollInterval: FiniteDuration,
    waitTimeout: FiniteDuration,
    /** Where `Document.text` is filled in from (ADR 0014); `None` means the git top level
      * of the working directory.
      */
    sourceRoot: Option[Path],
    fillText: Boolean
)

final case class RegisterRepoOptions(
    repo: RepoSlug,
    cloneUrl: Option[String],
    defaultBranch: String,
    visibility: Visibility
)

final case class IssueTokenOptions(
    name: String,
    repos: NonEmptyList[RepoSlug],
    expiresIn: Option[FiniteDuration]
)

object CliCommands {

  private val ShaPattern = "^([0-9a-f]{40}|[0-9a-f]{64})$".r

  private given Argument[Uri] = new Argument[Uri] {
    override def read(string: String): ValidatedNel[String, Uri] =
      Uri.fromString(string).leftMap(err => s"Invalid URI '$string': ${err.details}").toValidatedNel

    override def defaultMetavar: String = "url"
  }

  private given Argument[Path] = new Argument[Path] {
    override def read(string: String): ValidatedNel[String, Path] =
      if string.trim.isEmpty then Validated.invalidNel("Path must not be empty")
      else Validated.validNel(Path(string))

    override def defaultMetavar: String = "path"
  }

  private given Argument[RepoSlug] = new Argument[RepoSlug] {
    override def read(string: String): ValidatedNel[String, RepoSlug] =
      RepoSlug.parse(string).toValidatedNel

    override def defaultMetavar: String = "org/name"
  }

  private given Argument[Visibility] = new Argument[Visibility] {
    override def read(string: String): ValidatedNel[String, Visibility] =
      Visibility
        .fromWireName(string.toLowerCase)
        .leftMap(_ => s"Visibility must be public, internal, or private, got: '$string'")
        .toValidatedNel

    override def defaultMetavar: String = "public|internal|private"
  }

  private given Argument[SnapshotKind] = new Argument[SnapshotKind] {
    override def read(string: String): ValidatedNel[String, SnapshotKind] =
      SnapshotKind
        .fromWireName(string.toLowerCase)
        .leftMap(_ => s"Kind must be branch_head or release, got: '$string'")
        .toValidatedNel

    override def defaultMetavar: String = "branch_head|release"
  }

  private given Argument[FiniteDuration] = new Argument[FiniteDuration] {
    override def read(string: String): ValidatedNel[String, FiniteDuration] =
      try {
        Duration(string) match {
          case finite: FiniteDuration if finite > Duration.Zero => Validated.validNel(finite)
          case _                                                => Validated.invalidNel(s"Duration must be positive and finite, got: '$string'")
        }
      } catch {
        case _: NumberFormatException =>
          Validated.invalidNel(s"Invalid duration '$string' (e.g. '30s', '15m', '90d')")
      }

    override def defaultMetavar: String = "duration"
  }

  private def validateSha(raw: String): ValidatedNel[String, String] = {
    val normalized = raw.trim.toLowerCase
    if ShaPattern.matches(normalized) then Validated.validNel(normalized)
    else
      Validated.invalidNel(
        s"Commit SHA must be a full 40- or 64-character hex string, got: '$raw'"
      )
  }

  private def validateCloneUrl(url: String): ValidatedNel[String, String] =
    if url.startsWith("https://") || url.startsWith("http://") || url.startsWith("ssh://") ||
      url.startsWith("git@")
    then Validated.validNel(url)
    else
      Validated.invalidNel(s"clone-url must start with https://, http://, ssh://, or git@: '$url'")

  private val apiCmd: Opts[CliCommand] =
    Opts.subcommand("api", "Run the Horizon GraphQL API server role.")(Opts(CliCommand.Api))

  private val workerCmd: Opts[CliCommand] =
    Opts.subcommand("worker", "Run the Horizon background ingest worker, reaper, and GC role.")(
      Opts(CliCommand.Worker)
    )

  private val uploadCmd: Opts[CliCommand] =
    Opts.subcommand("upload", "Upload an aggregated SCIP index to Horizon.") {
      val url =
        Opts
          .option[Uri]("url", help = "Horizon base URL or GraphQL endpoint.")
          .orElse(Opts.env[Uri]("HORIZON_URL", help = "Horizon base URL or GraphQL endpoint."))
      val indexPath =
        Opts.option[Path]("index", short = "i", help = "Path to the aggregated index.scip file.")
      val repo =
        Opts
          .option[RepoSlug]("repo", short = "r", help = "Repository in org/name format.")
          .orElse(Opts.env[RepoSlug]("GITHUB_REPOSITORY", help = "Repository in org/name format."))
      val cloneUrl =
        Opts
          .option[String](
            "clone-url",
            help = "Git clone URL, recorded as repository metadata (optional)."
          )
          .mapValidated(validateCloneUrl)
          .orNone
      val defaultBranch =
        Opts
          .option[String]("default-branch", help = "Repository default branch.")
          .withDefault("main")
      val visibility =
        Opts
          .option[Visibility](
            "visibility",
            help = "Repository visibility (public|internal|private)."
          )
          .withDefault(Visibility.Internal)
      val commitSha =
        Opts
          .option[String]("commit", short = "c", help = "Full git commit SHA (40 or 64 hex chars).")
          .orElse(Opts.env[String]("GITHUB_SHA", help = "Full git commit SHA."))
          .mapValidated(validateSha)
      val ref =
        Opts
          .option[String]("ref", help = "Git ref (e.g. refs/heads/main or refs/tags/v1.0.0).")
          .orElse(Opts.env[String]("GITHUB_REF", help = "Git ref."))
      val kind =
        Opts
          .option[SnapshotKind](
            "kind",
            help = "Snapshot profile (branch_head|release). Defaults to release for refs/tags/*."
          )
          .orNone
      val toolName =
        Opts.option[String]("tool", help = "Indexer tool name.").withDefault("scip-java")
      val token =
        Opts
          .option[String]("token", help = "CI bearer token (upload token or OIDC JWT).")
          .orElse(Opts.env[String]("HORIZON_UPLOAD_TOKEN", help = "Fallback CI upload token."))
          .orNone
      val oidcAudience =
        Opts
          .option[String]("oidc-audience", help = "Audience requested from GitHub Actions OIDC.")
          .withDefault("horizon")
      val waitForReady =
        Opts.flag("wait", short = "w", help = "Poll ingestJob until READY or FAILED.").orFalse
      val pollInterval =
        Opts
          .option[FiniteDuration]("poll-interval", help = "Polling interval when --wait is set.")
          .withDefault(2.seconds)
      val waitTimeout =
        Opts
          .option[FiniteDuration](
            "wait-timeout",
            help = "Maximum wait duration when --wait is set."
          )
          .withDefault(15.minutes)
      val sourceRoot =
        Opts
          .option[Path](
            "source-root",
            help = "Checkout to fill in missing source text from (default: the git top level " +
              "of the working directory). Files outside it are never read."
          )
          .orNone
      val noFillText =
        Opts
          .flag(
            "no-fill-text",
            help = "Upload the index as the indexer wrote it, without filling in source text."
          )
          .orFalse

      val core =
        (
          url,
          indexPath,
          repo,
          cloneUrl,
          defaultBranch,
          visibility,
          commitSha,
          ref,
          kind,
          toolName
        ).tupled
      val authAndWait = (token, oidcAudience, waitForReady, pollInterval, waitTimeout).tupled
      val sources     = (sourceRoot, noFillText).tupled

      (core, authAndWait, sources).mapN {
        case (
              (u, idx, rp, clone, branch, vis, sha, rf, maybeKind, tool),
              (tok, aud, waitFlag, poll, timeout),
              (root, noFill)
            ) =>
          val resolvedKind =
            maybeKind.getOrElse(
              if rf.startsWith("refs/tags/") then SnapshotKind.Release else SnapshotKind.BranchHead
            )
          CliCommand.Upload(
            UploadOptions(
              url = u,
              indexPath = idx,
              repo = rp,
              cloneUrl = clone,
              defaultBranch = branch,
              visibility = vis,
              commitSha = sha,
              ref = rf,
              kind = resolvedKind,
              toolName = tool,
              token = tok,
              oidcAudience = aud,
              waitForReady = waitFlag,
              pollInterval = poll,
              waitTimeout = timeout,
              sourceRoot = root,
              fillText = !noFill
            )
          )
      }
    }

  private val registerRepoCmd: Opts[CliCommand] =
    Opts.subcommand("repo", "Repository administration commands.") {
      Opts.subcommand("register", "Register or update a repository row in Postgres.") {
        (
          Opts.option[RepoSlug]("repo", short = "r", help = "Repository in org/name format."),
          Opts
            .option[String](
              "clone-url",
              help = "Git clone URL, recorded as repository metadata (optional)."
            )
            .mapValidated(validateCloneUrl)
            .orNone,
          Opts
            .option[String]("default-branch", help = "Repository default branch.")
            .withDefault("main"),
          Opts
            .option[Visibility](
              "visibility",
              help = "Repository visibility (public|internal|private)."
            )
            .withDefault(Visibility.Internal)
        ).mapN((repo, cloneUrl, defaultBranch, visibility) =>
          CliCommand.RegisterRepo(RegisterRepoOptions(repo, cloneUrl, defaultBranch, visibility))
        )
      }
    }

  private val tokenCmd: Opts[CliCommand] =
    Opts.subcommand("token", "Manage fallback scoped CI upload tokens in Postgres.") {
      val issue = Opts.subcommand("issue", "Issue a new upload token scoped to one or more repos.") {
        (
          Opts.option[String]("name", short = "n", help = "Human-readable token label."),
          Opts.options[RepoSlug](
            "repo",
            short = "r",
            help = "Repository in org/name format (repeatable)."
          ),
          Opts
            .option[FiniteDuration]("expires-in", help = "Optional lifetime (e.g. 90d, 24h).")
            .orNone
        ).mapN((name, repos, expiresIn) =>
          CliCommand.IssueToken(IssueTokenOptions(name, repos, expiresIn))
        )
      }
      val list = Opts.subcommand("list", "List all upload tokens (secrets are never displayed).")(
        Opts(CliCommand.ListTokens)
      )
      val revoke = Opts.subcommand("revoke", "Revoke an upload token by numeric id.") {
        Opts
          .option[Long]("id", help = "Upload token id.")
          .map(id => CliCommand.RevokeToken(UploadTokenId(id)))
      }
      issue.orElse(list).orElse(revoke)
    }

  private val horizonUrl: Opts[Uri] =
    Opts
      .option[Uri]("url", help = "Horizon base URL.")
      .orElse(Opts.env[Uri]("HORIZON_URL", help = "Horizon base URL."))

  private val loginCmd: Opts[CliCommand] =
    Opts.subcommand("login", "Log in to Horizon through GHE (device flow) for editor use.")(
      horizonUrl.map(CliCommand.Login(_))
    )

  private val logoutCmd: Opts[CliCommand] =
    Opts.subcommand("logout", "Revoke and forget the editor session for a Horizon URL.")(
      horizonUrl.map(CliCommand.Logout(_))
    )

  private val lspCmd: Opts[CliCommand] =
    Opts.subcommand(
      "lsp",
      "Run the language server on stdin/stdout (cross-repository navigation, ADR 0010)."
    )(horizonUrl.orNone.map(CliCommand.Lsp(_)))

  private val mcpCmd: Opts[CliCommand] =
    Opts.subcommand(
      "mcp",
      "Run the MCP server for coding agents on stdin/stdout (cross-repository code search, ADR 0011)."
    )(horizonUrl.orNone.map(CliCommand.Mcp(_)))

  val opts: Opts[CliCommand] =
    apiCmd
      .orElse(workerCmd)
      .orElse(uploadCmd)
      .orElse(registerRepoCmd)
      .orElse(tokenCmd)
      .orElse(loginCmd)
      .orElse(logoutCmd)
      .orElse(lspCmd)
      .orElse(mcpCmd)

  val command: Command[CliCommand] =
    Command(
      name = "horizon",
      header = "Horizon cross-repository code intelligence server, worker, uploader, and admin CLI."
    )(opts)
}
