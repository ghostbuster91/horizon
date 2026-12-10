package horizon.cli

import scala.concurrent.duration.*

import cats.data.{NonEmptyList, Validated, ValidatedNel}
import cats.syntax.all.*
import com.monovore.decline.{Argument, Command, Opts}
import fs2.io.file.Path
import org.http4s.Uri
import smithy4s.Document

import horizon.auth.{CipherKeyId, UploadTokenId}
import horizon.db.SnapshotKind
import horizon.mcp.McpServer
import horizon.mcp.tools.HorizonTools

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

/** One `--index` of `horizon upload` (ADR 0049): the index, and where it is rooted when
  * its own `project_root` cannot say (`--index <file>=<directory>`).
  */
final case class IndexArgument(path: Path, root: Option[Path])

object IndexArgument {

  /** `<file>` or `<file>=<directory>`, split at the last `=`. Nothing after it is no
    * directory, which is how a file whose own name has an `=` in it is given: `<file>=`.
    */
  def parse(raw: String): Either[String, IndexArgument] = {
    val (file, directory) = raw.lastIndexOf('=') match {
      case -1 => (raw, "")
      case at => (raw.take(at), raw.drop(at + 1))
    }
    if file.trim.isEmpty then Left(s"--index needs the index's path, got: '$raw'")
    else Right(IndexArgument(Path(file), Option.when(directory.trim.nonEmpty)(Path(directory))))
  }
}

enum CliCommand {
  case Api
  case Worker
  case Upload(options: UploadOptions)
  case Indexed(options: IndexedOptions)
  case RegisterRepo(options: RegisterRepoOptions)
  case IssueToken(options: IssueTokenOptions)
  case IssueArtifactToken(name: String, expiresIn: Option[FiniteDuration])
  case ListTokens
  case RevokeToken(id: UploadTokenId)
  case RotateSessionKey
  case ListSessionKeys
  case RetireSessionKey(id: CipherKeyId)
  case Login(url: Uri)
  case Logout(url: Uri)
  case Lsp(url: Option[Uri])
  case Mcp(url: Option[Uri])

  /** The artifact indexer role (ADR 0037). */
  case Indexer(options: IndexerOptions)

  /** One MCP tool call from the command line (`horizon mcp <tool> ...`), arguments as the
    * tool's input schema shapes them. `jsonl` names the result's list member to print one
    * element per line of (`--jsonl`), instead of the whole result.
    */
  case McpCall(url: Option[Uri], tool: String, arguments: Document, jsonl: Option[String])
}

final case class UploadOptions(
    url: Uri,
    /** `--index`, once for each index of the job (ADR 0049). */
    indexes: NonEmptyList[IndexArgument],
    repo: RepoSlug,
    defaultBranch: String,
    /** `--commit`: the commit to upload, when it is not the one checked out
      * (`CheckoutCommit`).
      */
    commit: Option[String],
    ref: String,
    kind: SnapshotKind,
    token: Option[String],
    /** A GHE token that can read the repository, for an upload-token upload: Horizon asks
      * GHE with it how visible the repository is (ADR 0018).
      */
    gheToken: Option[String],
    oidcAudience: String,
    waitForReady: Boolean,
    pollInterval: FiniteDuration,
    waitTimeout: FiniteDuration,
    /** Where `Document.text` is filled in from (ADR 0014); `None` means the git top level
      * of the working directory.
      */
    sourceRoot: Option[Path],
    fillText: Boolean,
    /** `GITHUB_SHA`: the commit GHE started the Actions job for. */
    jobCommit: Option[String] = None,
    /** Whether this runs in an Actions `pull_request` job (`GITHUB_EVENT_NAME`). GHE starts
      * one for the pull request's *merge* commit, which is then what `jobCommit` is and
      * what `actions/checkout` checks out by default.
      */
    pullRequest: Boolean = false,
    /** `GITHUB_EVENT_PATH`: the event payload GHE leaves on the runner. A pull request's
      * names the head commit the job was started for, which nothing else does.
      */
    eventPath: Option[Path] = None,
    /** `--dependencies`: scip-java's `*dependencies.txt` files, or targetroots holding them
      * (ADR 0036). Empty means scip-java's default targetroots under the source root.
      */
    dependencyPaths: List[Path] = Nil,
    /** `--aliases`: files stating which package names are one package (ADR 0051), beside
      * the `*.aliases.txt` found where the dependency lists are.
      */
    aliasPaths: List[Path] = Nil,
    /** `--all-packages-local`: the repository publishes nothing, so every package its
      * indexes define is uploaded as a local package (ADR 0053).
      */
    allPackagesLocal: Boolean = false
) {

  /** Which commit to upload: `--commit`, or what the checkout and the job say. */
  def commitSource: CommitSource = CommitSource(commit, jobCommit, pullRequest, eventPath)
}

/** What decides which commit an upload is of (`CheckoutCommit`): `--commit`, and in an
  * Actions job the commit it was started for, whether it is a pull request's, and its event
  * payload.
  */
final case class CommitSource(
    commit: Option[String],
    jobCommit: Option[String],
    pullRequest: Boolean,
    eventPath: Option[Path]
)

/** `horizon indexed`: the upload `horizon upload` would make, less the index (ADR 0030).
  *
  * With `release`, it asks for more than a yes or no: that the commit's snapshot, which a
  * branch uploaded, be marked as the release `ref` names (ADR 0050), so that the job has
  * no index to build.
  */
final case class IndexedOptions(
    url: Uri,
    repo: RepoSlug,
    ref: String,
    kind: SnapshotKind,
    release: Option[ReleaseOption],
    token: Option[String],
    gheToken: Option[String],
    oidcAudience: String,
    sourceRoot: Option[Path],
    commitSource: CommitSource
)

final case class RegisterRepoOptions(
    repo: RepoSlug,
    defaultBranch: String
)

/** `horizon indexer`. `repositories` are the only Maven repositories it fetches from. */
final case class IndexerOptions(
    url: Uri,
    token: String,
    repositories: NonEmptyList[String],
    scipJava: Option[Path],
    pollInterval: FiniteDuration,
    buildTimeout: FiniteDuration,
    once: Boolean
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

  private given Argument[IndexArgument] = new Argument[IndexArgument] {
    override def read(string: String): ValidatedNel[String, IndexArgument] =
      IndexArgument.parse(string).toValidatedNel

    override def defaultMetavar: String = "file[=directory]"
  }

  private given Argument[RepoSlug] = new Argument[RepoSlug] {
    override def read(string: String): ValidatedNel[String, RepoSlug] =
      RepoSlug.parse(string).toValidatedNel

    override def defaultMetavar: String = "org/name"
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

  private val apiCmd: Opts[CliCommand] =
    Opts.subcommand("api", "Run the Horizon GraphQL API server role.")(Opts(CliCommand.Api))

  private val workerCmd: Opts[CliCommand] =
    Opts.subcommand("worker", "Run the Horizon background ingest worker, reaper, and GC role.")(
      Opts(CliCommand.Worker)
    )

  // What an upload is of, and with which credential: `upload` and `indexed`, which asks
  // about the upload it would make (ADR 0030), read them the same way.
  private val uploadUrl: Opts[Uri] =
    Opts
      .option[Uri]("url", help = "Horizon base URL or GraphQL endpoint.")
      .orElse(Opts.env[Uri]("HORIZON_URL", help = "Horizon base URL or GraphQL endpoint."))

  private val uploadRepo: Opts[RepoSlug] =
    Opts
      .option[RepoSlug]("repo", short = "r", help = "Repository in org/name format.")
      .orElse(Opts.env[RepoSlug]("GITHUB_REPOSITORY", help = "Repository in org/name format."))

  private val uploadCommit: Opts[Option[String]] =
    Opts
      .option[String](
        "commit",
        short = "c",
        help = "Full git commit SHA (40 or 64 hex chars). Defaults to the commit checked " +
          "out in the source root."
      )
      .mapValidated(validateSha)
      .orNone

  private val uploadJobCommit: Opts[Option[String]] =
    Opts
      .env[String]("GITHUB_SHA", help = "The commit GitHub Actions started the job for.")
      .mapValidated(validateSha)
      .orNone

  private val uploadPullRequest: Opts[Boolean] =
    Opts
      .env[String]("GITHUB_EVENT_NAME", help = "The GitHub Actions event the job runs for.")
      .orNone
      .map(_.contains("pull_request"))

  private val uploadEventPath: Opts[Option[Path]] =
    Opts.env[Path]("GITHUB_EVENT_PATH", help = "The GitHub Actions event payload.").orNone

  private val uploadRef: Opts[String] =
    Opts
      .option[String]("ref", help = "Git ref (e.g. refs/heads/main or refs/tags/v1.0.0).")
      .orElse(Opts.env[String]("GITHUB_REF", help = "Git ref."))

  private val uploadKind: Opts[Option[SnapshotKind]] =
    Opts
      .option[SnapshotKind](
        "kind",
        help = "Snapshot profile (branch_head|release). Defaults to release for refs/tags/*."
      )
      .orNone

  private val uploadToken: Opts[Option[String]] =
    Opts
      .option[String](
        "token",
        help = "Upload token or OIDC JWT. Without one: the GitHub Actions OIDC token, " +
          "then the session `horizon login` stored for --url."
      )
      .orElse(Opts.env[String]("HORIZON_UPLOAD_TOKEN", help = "Fallback CI upload token."))
      .orNone

  private val uploadGheToken: Opts[Option[String]] =
    Opts
      .option[String](
        "ghe-token",
        help = "GHE token that can read the repository; an upload token needs one, for GHE " +
          "to say how visible the repository is. Sent to Horizon, which uses it once."
      )
      .orElse(Opts.env[String]("HORIZON_GHE_TOKEN", help = "GHE token for --ghe-token."))
      .orNone

  private val uploadOidcAudience: Opts[String] =
    Opts
      .option[String]("oidc-audience", help = "Audience requested from GitHub Actions OIDC.")
      .withDefault("horizon")

  private val uploadSourceRoot: Opts[Option[Path]] =
    Opts
      .option[Path](
        "source-root",
        help = "Checkout to fill in missing source text from (default: the git top level " +
          "of the working directory). Files outside it are never read."
      )
      .orNone

  private val uploadDependencies: Opts[List[Path]] =
    Opts
      .options[Path](
        "dependencies",
        help = "A *dependencies.txt written by scip-java's build plugins, or a targetroot " +
          "holding them; repeatable. Sent as the build's resolved dependencies (default: " +
          "target/scip-targetroot and build/scip-targetroot under the source root)."
      )
      .orEmpty

  private val uploadAliases: Opts[List[Path]] =
    Opts
      .options[Path](
        "aliases",
        help = "A file stating which package names are one package; repeatable. Two " +
          "package names to a line for two builds of one package (foo_3, foo_2.13), four " +
          "fields for a copy: a package, its version, the package it carries and that " +
          "one's version. Read beside every *.aliases.txt in the targetroots."
      )
      .orEmpty

  private val uploadCmd: Opts[CliCommand] =
    Opts.subcommand("upload", "Upload a commit's SCIP indexes to Horizon, as one index.") {
      val indexes =
        Opts.options[IndexArgument](
          "index",
          short = "i",
          help = "Path to an index.scip of the commit; repeatable, one for each indexer or " +
            "build, and all of them are uploaded as one index. `<file>=<directory>` says " +
            "where the index is rooted (the directory its indexer ran in), for one whose own " +
            "project root is not a directory of this machine."
        )
      val defaultBranch =
        Opts
          .option[String](
            "default-branch",
            help = "Repository default branch. Only an Actions upload's is recorded; with an " +
              "upload token or a `horizon login` session, GHE says which it is."
          )
          .withDefault("main")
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
      val noFillText =
        Opts
          .flag(
            "no-fill-text",
            help =
              "Upload without filling in source text or adding the commit's other tracked files: one index as its indexer wrote it, several still merged into one."
          )
          .orFalse

      val allPackagesLocal =
        Opts
          .flag(
            "all-packages-local",
            help = "This repository publishes nothing: upload every package its indexes " +
              "define as the repository's own code, joined with no other repository's. " +
              "Each is renamed (maven/g/app_3 becomes ./maven/g/app), so its modules stay " +
              "apart. Its symbols are then asked about with the repository named, or by " +
              "position. Not for a release."
          )
          .orFalse

      val core =
        (
          uploadUrl,
          indexes,
          uploadRepo,
          defaultBranch,
          uploadCommit,
          uploadRef,
          uploadKind
        ).tupled
      val authAndWait =
        (
          uploadToken,
          uploadGheToken,
          uploadOidcAudience,
          waitForReady,
          pollInterval,
          waitTimeout
        ).tupled
      val sources =
        (
          uploadSourceRoot,
          noFillText,
          uploadJobCommit,
          uploadPullRequest,
          uploadEventPath,
          uploadDependencies,
          uploadAliases,
          allPackagesLocal
        ).tupled

      (core, authAndWait, sources).tupled.mapValidated {
        case (
              (u, idx, rp, branch, sha, rf, maybeKind),
              (tok, ghe, aud, waitFlag, poll, timeout),
              (root, noFill, jobSha, pull, payload, deps, aliases, local)
            ) =>
          val resolvedKind = kindOf(maybeKind, rf)
          Validated.condNel(
            !(local && resolvedKind == SnapshotKind.Release),
            CliCommand.Upload(
              UploadOptions(
                url = u,
                indexes = idx,
                repo = rp,
                defaultBranch = branch,
                commit = sha,
                ref = rf,
                kind = resolvedKind,
                token = tok,
                gheToken = ghe,
                oidcAudience = aud,
                waitForReady = waitFlag,
                pollInterval = poll,
                waitTimeout = timeout,
                sourceRoot = root,
                fillText = !noFill,
                jobCommit = jobSha,
                pullRequest = pull,
                eventPath = payload,
                dependencyPaths = deps,
                aliasPaths = aliases,
                allPackagesLocal = local
              )
            ),
            // A release is kept for the packages it provides (ADR 0050), and this one
            // would provide none.
            "--all-packages-local does not go with a release: a repository that publishes " +
              "nothing has no release for another to resolve into. Upload its branches only, " +
              "or drop the flag if it does publish."
          )
      }
    }

  /** `--kind`, or a release for a tag and a branch head for anything else. */
  private def kindOf(kind: Option[SnapshotKind], ref: String): SnapshotKind =
    kind.getOrElse(
      if ref.startsWith("refs/tags/") then SnapshotKind.Release else SnapshotKind.BranchHead
    )

  private val indexedCmd: Opts[CliCommand] =
    Opts.subcommand(
      "indexed",
      "Exit 0 if Horizon already has the snapshot this upload would make (same repository, " +
        "commit, ref and kind), so it can be skipped; 1 otherwise, an error included. " +
        "Takes upload's options, without the index. With --packages or --release-version, " +
        "asks instead that the commit's branch snapshot be marked as the release --ref " +
        "names, and exits 0 if it is that release."
    ) {
      val packages =
        Opts
          .option[Path](
            "packages",
            help = "What the release publishes: a file with a package and its version on " +
              "each line (maven/<group>/<artifact> 1.2.3). The commit's snapshot is marked " +
              "as the release if it provides every one of them."
          )
          .orNone
      val releaseVersion =
        Opts
          .option[String](
            "release-version",
            help = "The short form of --packages for a repository of one version: every " +
              "package the commit's snapshot provides, at this version."
          )
          .orNone
      val release: Opts[Option[ReleaseOption]] =
        (packages, releaseVersion).tupled.mapValidated {
          case (Some(file), None)    => Validated.validNel(Some(ReleaseOption.Packages(file)))
          case (None, Some(version)) => Validated.validNel(Some(ReleaseOption.Version(version)))
          case (None, None)          => Validated.validNel(None)
          case (Some(_), Some(_))    =>
            Validated.invalidNel("--packages and --release-version do not go together.")
        }
      (
        (uploadUrl, uploadRepo, uploadCommit, uploadRef, uploadKind, release).tupled,
        (uploadToken, uploadGheToken, uploadOidcAudience).tupled,
        (uploadSourceRoot, uploadJobCommit, uploadPullRequest, uploadEventPath).tupled
      ).mapN {
        case (
              (url, repo, commit, ref, kind, release),
              (token, gheToken, audience),
              (root, jobCommit, pullRequest, eventPath)
            ) =>
          CliCommand.Indexed(
            IndexedOptions(
              url = url,
              repo = repo,
              ref = ref,
              kind = kindOf(kind, ref),
              release = release,
              token = token,
              gheToken = gheToken,
              oidcAudience = audience,
              sourceRoot = root,
              commitSource = CommitSource(commit, jobCommit, pullRequest, eventPath)
            )
          )
      }
    }

  private val registerRepoCmd: Opts[CliCommand] =
    Opts.subcommand("repo", "Repository administration commands.") {
      Opts.subcommand(
        "register",
        "Register a repository, so an upload token can be issued for it. It stays private " +
          "until its first upload, which records the visibility GHE reports."
      ) {
        (
          Opts.option[RepoSlug]("repo", short = "r", help = "Repository in org/name format."),
          Opts
            .option[String](
              "default-branch",
              help = "Default branch to record until the first upload, which records GHE's. " +
                "Ignored for a repository that is already registered."
            )
            .withDefault("main")
        ).mapN((repo, defaultBranch) =>
          CliCommand.RegisterRepo(RegisterRepoOptions(repo, defaultBranch))
        )
      }
    }

  private val tokenCmd: Opts[CliCommand] =
    Opts.subcommand("token", "Manage fallback scoped CI upload tokens in Postgres.") {
      val issue = Opts.subcommand(
        "issue",
        "Issue a new upload token: scoped to one or more repos, or, with --artifacts, an " +
          "artifact indexer's."
      ) {
        (
          Opts.option[String]("name", short = "n", help = "Human-readable token label."),
          Opts
            .options[RepoSlug](
              "repo",
              short = "r",
              help = "Repository in org/name format (repeatable)."
            )
            .orEmpty,
          Opts
            .flag(
              "artifacts",
              help = "An artifact indexer's token (`horizon indexer`): it claims the Maven " +
                "artifacts an admin approved and uploads their indexes, and nothing else."
            )
            .orFalse,
          Opts
            .option[FiniteDuration]("expires-in", help = "Optional lifetime (e.g. 90d, 24h).")
            .orNone
        ).tupled.mapValidated {
          case (name, Nil, true, expiresIn) =>
            Validated.validNel(CliCommand.IssueArtifactToken(name, expiresIn))
          case (name, first :: rest, false, expiresIn) =>
            Validated.validNel(
              CliCommand.IssueToken(IssueTokenOptions(name, NonEmptyList(first, rest), expiresIn))
            )
          case (_, Nil, false, _) =>
            Validated.invalidNel("Give the token its repositories (--repo), or --artifacts.")
          case (_, _, true, _) =>
            Validated.invalidNel(
              "--artifacts and --repo do not go together: an artifact indexer's token is " +
                "bound to no repository."
            )
        }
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

  private val indexerCmd: Opts[CliCommand] =
    Opts.subcommand(
      "indexer",
      "Run the artifact indexer role: index the Maven artifacts an admin approved, from " +
        "what they published, and upload the indexes. Needs scip-java and a JDK."
    ) {
      (
        uploadUrl,
        Opts
          .option[String](
            "token",
            help = "The indexer's token, from `horizon token issue --artifacts`."
          )
          .orElse(Opts.env[String]("HORIZON_INDEXER_TOKEN", help = "The indexer's token.")),
        Opts
          .options[String](
            "repository",
            help = "A Maven repository to fetch from (repeatable). Only these are read, and " +
              "what is fetched becomes readable by every signed-in person, so name one that " +
              s"serves private libraries only on purpose. Default: ${ArtifactSource.MavenCentral}."
          )
          .withDefault(NonEmptyList.one(ArtifactSource.MavenCentral)),
        Opts
          .option[Path](
            "scip-java",
            help = "The scip-java launcher, one with `index-artifact` (default: on PATH)."
          )
          .orNone,
        Opts
          .option[FiniteDuration]("poll-interval", help = "How often to ask for work when idle.")
          .withDefault(30.seconds),
        Opts
          .option[FiniteDuration](
            "build-timeout",
            help = "How long one scip-java run may take. Keep it under the server's lease " +
              "on a job (30 minutes)."
          )
          .withDefault(20.minutes),
        Opts.flag("once", help = "Stop when nothing is waiting, instead of asking again.").orFalse
      ).mapN((url, token, repositories, scipJava, interval, timeout, once) =>
        CliCommand.Indexer(
          IndexerOptions(url, token, repositories, scipJava, interval, timeout, once)
        )
      )
    }

  private val sessionKeyCmd: Opts[CliCommand] =
    Opts.subcommand(
      "session-key",
      "Manage the data keys that seal the GHE tokens Horizon retains (ADR 0024)."
    ) {
      val rotate = Opts.subcommand(
        "rotate",
        "Make a new data key under the configured master key. New sessions are sealed with " +
          "it; sessions sealed under older keys keep working."
      )(Opts(CliCommand.RotateSessionKey))
      val list = Opts.subcommand("list", "List the data keys (key material is never displayed).")(
        Opts(CliCommand.ListSessionKeys)
      )
      val retire = Opts.subcommand(
        "retire",
        "Delete a data key. Every session sealed under it stops authenticating."
      ) {
        Opts
          .option[Int]("id", help = "Data key id.")
          .map(id => CliCommand.RetireSessionKey(CipherKeyId(id)))
      }
      rotate.orElse(list).orElse(retire)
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

  /** With a tool name, one call of that tool, printed as JSON; without, the server. The
    * tools are listed from the model, so a schema it cannot derive leaves only the server,
    * which then fails at startup naming the shape (and `JsonSchemasSuite` fails first).
    */
  private val mcpCmd: Opts[CliCommand] =
    Opts.subcommand(
      "mcp",
      "Run the MCP server for coding agents on stdin/stdout (cross-repository code search, ADR 0011), or call one of its tools: `horizon mcp <tool> --help`."
    )(
      McpServer
        .tools(using HorizonTools)
        .fold(_ => Opts.never, McpToolCommands.opts(_, horizonUrl.orNone))
        .orElse(horizonUrl.orNone.map(CliCommand.Mcp(_)))
    )

  val opts: Opts[CliCommand] =
    apiCmd
      .orElse(workerCmd)
      .orElse(uploadCmd)
      .orElse(indexedCmd)
      .orElse(registerRepoCmd)
      .orElse(tokenCmd)
      .orElse(sessionKeyCmd)
      .orElse(loginCmd)
      .orElse(logoutCmd)
      .orElse(lspCmd)
      .orElse(mcpCmd)
      .orElse(indexerCmd)

  val command: Command[CliCommand] =
    Command(
      name = "horizon",
      header = "Horizon cross-repository code intelligence server, worker, uploader, and admin CLI."
    )(opts)
}
