package horizon.api

import cats.effect.IO
import cats.effect.syntax.all.*
import cats.syntax.all.*
import skunk.codec.all.*
import skunk.exception.PostgresErrorException
import skunk.implicits.*
import skunk.{AppliedFragment, Command, Decoder}
import zio.query.ZQuery

import horizon.api.RegexLiterals.LiteralPredicate
import horizon.objects.{ObjectStore, ObjectStoreError, ObjectStoreException, ObjectUri}
import horizon.occurrence.SourceText
import horizon.telemetry.Log

/** Cross-repository text search (`searchText`, ADR 0039): Horizon's two-tier split applied
  * to file contents.
  *
  *   1. **Tier 1 (Postgres):** `source_text_search`'s `pg_trgm` GIN index narrows candidates
  *      to deduplicated default-branch-head documents (ADR 0027) that satisfy the caller's
  *      SQL ACLs (`RepoAccess.visible`, ADR 0013) plus any `repository`, `excludeRepository`
  *      and `path` filters. A `SET LOCAL statement_timeout` caps query latency.
  *   2. **Tier 2 (S3):** The API fetches candidate blobs in bounded parallel chunks from
  *      `source_uri`, verifies exact literal or linear-time RE2 regex matches via
  *      [[TextMatcher]], caps matches per file, and extracts 0-based line/column/snippets —
  *      stopping as soon as `limit` matches are collected.
  */
object TextSearch {

  val MinQueryLength: Int    = 3
  val DefaultLimit: Int      = 50
  val MaxLimit: Int          = 200
  val MaxMatchesPerFile: Int = 10
  val MaxCandidateFiles: Int = 200

  private val FetchChunkSize: Int           = 16
  private val FetchConcurrency: Int         = 8
  private val StatementTimeoutMs: Int       = 5000
  private val QueryCanceledSqlState: String = "57014"

  def search(
      args: SearchTextArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, TextSearchResult] =
    ViewerContext.access.flatMap { access =>
      ZQuery.fromZIO(
        Bridge.task(execute(env, access, args))(using env.resources.runner)
      )
    }

  private def execute(
      env: Env,
      access: RepoAccess,
      args: SearchTextArgs
  ): IO[TextSearchResult] = {
    val isRegex       = args.regex.getOrElse(false)
    val caseSensitive = args.caseSensitive.getOrElse(false)
    val limit         = args.first.getOrElse(DefaultLimit).max(1).min(MaxLimit)
    val repoFilter    = args.repository.map(r => (r.owner.trim, r.name.trim))
    val excludeFilter =
      args.excludeRepository.map(r => s"${r.owner.trim}/${r.name.trim}".toLowerCase)
    val pathFilter = args.path.flatMap(PathFilter.parse)

    for {
      plan <- IO.fromEither(
                buildPlan(args.query, isRegex, caseSensitive, repoFilter.isDefined)
                  .leftMap(GraphQLError(_))
              )
      candidates <- fetchCandidates(
                      env,
                      access,
                      plan.sqlPredicate,
                      plan.caseSensitiveSql,
                      repoFilter,
                      excludeFilter,
                      pathFilter
                    )
      (bounded, candidatesTruncated) =
        if candidates.size > MaxCandidateFiles then (candidates.take(MaxCandidateFiles), true)
        else (candidates, false)
      logger  = env.resources.runner.log(getClass.getName)
      result <- verifyCandidates(
                  env.resources.objects,
                  logger,
                  plan.matcher,
                  bounded,
                  candidatesTruncated,
                  limit
                )
    } yield result
  }

  private[api] final case class SearchPlan(
      matcher: TextMatcher,
      sqlPredicate: LiteralPredicate,
      caseSensitiveSql: Boolean
  )

  private[api] def buildPlan(
      query: String,
      isRegex: Boolean,
      caseSensitive: Boolean,
      hasRepoFilter: Boolean
  ): Either[String, SearchPlan] =
    if query.trim.length < MinQueryLength then
      Left(s"query must be at least $MinQueryLength characters")
    else if isRegex then
      TextMatcher.regex(query, caseSensitive).flatMap { matcher =>
        val pred = RegexLiterals.extract(query)
        if pred == LiteralPredicate.All && !hasRepoFilter then
          Left(
            "regex must include a literal of at least 3 alphanumeric characters, or restrict the search to a repository"
          )
        else
          // Regex candidate filtering always uses case-insensitive ILIKE (sound superset);
          // RE2J enforces exact case sensitivity against the fetched S3 source text.
          Right(SearchPlan(matcher, pred, caseSensitiveSql = false))
      }
    else {
      if !RegexLiterals.hasIndexableTrigram(query) && !hasRepoFilter then
        Left(
          "query must contain an alphanumeric sequence of at least 3 characters, or restrict the search to a repository"
        )
      else
        Right(
          SearchPlan(
            matcher = TextMatcher.literal(query, caseSensitive),
            sqlPredicate = LiteralPredicate.Lit(query),
            caseSensitiveSql = caseSensitive
          )
        )
    }

  private final case class CandidateRow(
      repoOwner: String,
      repoName: String,
      path: String,
      commitSha: String,
      sourceUri: String
  )

  private def fetchCandidates(
      env: Env,
      access: RepoAccess,
      predicate: LiteralPredicate,
      caseSensitiveSql: Boolean,
      repository: Option[(String, String)],
      excludeRepository: Option[String],
      pathFilter: Option[PathFilter]
  ): IO[List[CandidateRow]] = {
    val applied = Statements.candidatesQuery(
      access = access,
      predicate = predicate,
      caseSensitiveSql = caseSensitiveSql,
      repository = repository,
      excludeRepository = excludeRepository,
      pathFilter = pathFilter,
      limit = MaxCandidateFiles + 1
    )
    env.resources.pool
      .use { session =>
        session.transaction.use { _ =>
          session.execute(Statements.setStatementTimeout) *>
            session.execute(applied.fragment.query(Statements.candidateDecoder))(applied.argument)
        }
      }
      .adaptError {
        case err: PostgresErrorException if err.code == QueryCanceledSqlState =>
          GraphQLError("text search timed out; narrow the query or filter by repository or path")
      }
  }

  /** Streams candidate files in bounded chunks, fetching each chunk's texts from S3 in
    * parallel and stopping as soon as `limit` matches are collected and truncation is known.
    */
  private def verifyCandidates(
      objects: ObjectStore[IO],
      logger: Log[IO],
      matcher: TextMatcher,
      candidates: List[CandidateRow],
      candidatesTruncated: Boolean,
      limit: Int
  ): IO[TextSearchResult] = {
    def step(
        remaining: List[CandidateRow],
        accMatches: Vector[TextMatch],
        filesWithMatches: Int,
        anyFileTruncated: Boolean
    ): IO[TextSearchResult] =
      if remaining.isEmpty then
        IO.pure(
          TextSearchResult(
            matches = accMatches.toList,
            truncated = anyFileTruncated || candidatesTruncated,
            fileCount = filesWithMatches
          )
        )
      else {
        val (chunk, rest) = remaining.splitAt(FetchChunkSize)
        fetchChunkTexts(objects, logger, chunk).flatMap { textsByUri =>
          val (nextMatches, nextFiles, hitLimit, chunkTruncated) =
            collectChunk(chunk, textsByUri, matcher, accMatches, filesWithMatches, limit)
          val truncatedNow = anyFileTruncated || chunkTruncated
          if hitLimit then
            IO.pure(
              TextSearchResult(
                matches = nextMatches.toList,
                truncated = true,
                fileCount = nextFiles
              )
            )
          else if nextMatches.size >= limit then
            // We reached `limit` exactly on the final match of this chunk: if more
            // candidates remain (or Postgres hit its candidate cap), check whether another
            // match exists only if we haven't already observed truncation.
            if truncatedNow || candidatesTruncated then
              IO.pure(
                TextSearchResult(
                  matches = nextMatches.toList,
                  truncated = true,
                  fileCount = nextFiles
                )
              )
            else if rest.isEmpty then
              IO.pure(
                TextSearchResult(
                  matches = nextMatches.toList,
                  truncated = false,
                  fileCount = nextFiles
                )
              )
            else
              // Probe remaining chunks to know if there is at least 1 more match.
              probeMore(objects, logger, matcher, rest).map { moreExists =>
                TextSearchResult(
                  matches = nextMatches.toList,
                  truncated = moreExists,
                  fileCount = nextFiles
                )
              }
          else step(rest, nextMatches, nextFiles, truncatedNow)
        }
      }

    step(candidates, Vector.empty, 0, anyFileTruncated = false)
  }

  private def probeMore(
      objects: ObjectStore[IO],
      logger: Log[IO],
      matcher: TextMatcher,
      remaining: List[CandidateRow]
  ): IO[Boolean] =
    if remaining.isEmpty then IO.pure(false)
    else {
      val (chunk, rest) = remaining.splitAt(FetchChunkSize)
      fetchChunkTexts(objects, logger, chunk).flatMap { textsByUri =>
        val found = chunk.exists { row =>
          textsByUri
            .get(row.sourceUri)
            .exists(text => matcher.findMatches(text, 1).matches.nonEmpty)
        }
        if found then IO.pure(true) else probeMore(objects, logger, matcher, rest)
      }
    }

  private def collectChunk(
      chunk: List[CandidateRow],
      textsByUri: Map[String, String],
      matcher: TextMatcher,
      accMatches: Vector[TextMatch],
      filesWithMatches: Int,
      limit: Int
  ): (Vector[TextMatch], Int, Boolean, Boolean) = {
    @scala.annotation.tailrec
    def loop(
        rows: List[CandidateRow],
        matches: Vector[TextMatch],
        files: Int,
        anyTruncated: Boolean
    ): (Vector[TextMatch], Int, Boolean, Boolean) =
      rows match {
        case Nil         => (matches, files, false, anyTruncated)
        case row :: tail =>
          textsByUri.get(row.sourceUri) match {
            case None       => loop(tail, matches, files, anyTruncated)
            case Some(text) =>
              val found = matcher.findMatches(text, MaxMatchesPerFile)
              if found.matches.isEmpty then loop(tail, matches, files, anyTruncated)
              else {
                val room = limit - matches.size
                if room <= 0 then
                  // We already filled `limit` and just proved at least one more match exists.
                  (matches, files, true, true)
                else {
                  val converted = found.matches.take(room).map { m =>
                    TextMatch(
                      repoOwner = row.repoOwner,
                      repoName = row.repoName,
                      path = row.path,
                      commitSha = row.commitSha,
                      line = m.line,
                      column = m.column,
                      snippet = m.snippet
                    )
                  }
                  val overflowed = found.matches.size > room
                  val next       = matches ++ converted
                  val nextFiles  = files + 1
                  val nextTrunc  = anyTruncated || found.hasMore || overflowed
                  if overflowed then (next, nextFiles, true, true)
                  else loop(tail, next, nextFiles, nextTrunc)
                }
              }
          }
      }

    loop(chunk, accMatches, filesWithMatches, anyTruncated = false)
  }

  private def fetchChunkTexts(
      objects: ObjectStore[IO],
      logger: Log[IO],
      chunk: List[CandidateRow]
  ): IO[Map[String, String]] =
    chunk
      .map(_.sourceUri)
      .distinct
      .parTraverseN(FetchConcurrency)(uri => loadOne(objects, logger, uri).map(_.map(uri -> _)))
      .map(_.flatten.toMap)

  private def loadOne(
      objects: ObjectStore[IO],
      logger: Log[IO],
      uri: String
  ): IO[Option[String]] =
    ObjectUri.parse(uri) match {
      case Left(error) =>
        logger.warn(s"Malformed document source URI $uri: ${error.message}").as(None)
      case Right(parsed) =>
        objects
          .get(parsed)
          .flatMap(bytes => IO.blocking(SourceText.decode(bytes)))
          .flatMap {
            case Right(text) => IO.pure(Some(text))
            case Left(error) =>
              logger.warn(s"Unreadable source text at $uri: ${error.message}").as(None)
          }
          .recoverWith {
            case ObjectStoreException(ObjectStoreError.NotFound(_)) =>
              logger.warn(s"Missing source text object at $uri").as(None)
            case ObjectStoreException(error) =>
              logger.error(s"Object storage error reading $uri: ${error.message}") *>
                IO.raiseError(IllegalStateException("object storage unavailable"))
          }
    }

  /** Substring or glob filter over `document.relative_path` (case-insensitive). */
  private[api] enum PathFilter {
    case Substring(escapedLike: String)
    case Glob(likePattern: String, matchBasenameOrSubpath: Boolean)
  }

  private[api] object PathFilter {
    def parse(raw: String): Option[PathFilter] = {
      val trimmed = raw.trim
      if trimmed.isEmpty then None
      else if trimmed.contains('*') || trimmed.contains('?') then {
        val stripped = trimmed.dropWhile(_ == '/')
        if stripped.isEmpty then None
        else {
          val pattern = globToLike(stripped)
          // A glob starting with `*` (`%.conf`) already matches at any directory depth.
          // A glob without a leading `*` (`V?__*.sql`, `db/migration/*.sql`) matches
          // either from the repository root or after any `/`.
          Some(PathFilter.Glob(pattern, matchBasenameOrSubpath = !pattern.startsWith("%")))
        }
      } else Some(PathFilter.Substring(escapeLike(trimmed)))
    }

    private def globToLike(glob: String): String = {
      @scala.annotation.tailrec
      def loop(i: Int, prevStar: Boolean, acc: List[String]): String =
        if i >= glob.length then acc.reverse.mkString
        else
          glob.charAt(i) match {
            case '*' =>
              if prevStar then loop(i + 1, prevStar = true, acc)
              else loop(i + 1, prevStar = true, "%" :: acc)
            case '?' =>
              loop(i + 1, prevStar = false, "_" :: acc)
            case '\\' =>
              loop(i + 1, prevStar = false, "\\\\" :: acc)
            case '%' =>
              loop(i + 1, prevStar = false, "\\%" :: acc)
            case '_' =>
              loop(i + 1, prevStar = false, "\\_" :: acc)
            case c =>
              loop(i + 1, prevStar = false, c.toString :: acc)
          }

      loop(0, prevStar = false, Nil)
    }
  }

  private def escapeLike(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

  private object Statements {

    private val StatementTimeoutLiteral: String = s"${StatementTimeoutMs}ms"

    val setStatementTimeout: Command[skunk.Void] =
      sql"SET LOCAL statement_timeout = '#$StatementTimeoutLiteral'".command

    val candidateDecoder: Decoder[CandidateRow] =
      (text *: text *: text *: text *: text).to[CandidateRow]

    /** Builds the candidate query over default-branch heads (ADR 0027) with SQL ACLs
      * (ADR 0013), deduplicated per `(repo_id, relative_path)` so a repository indexed by
      * multiple tools on its default branch returns each file once.
      */
    def candidatesQuery(
        access: RepoAccess,
        predicate: LiteralPredicate,
        caseSensitiveSql: Boolean,
        repository: Option[(String, String)],
        excludeRepository: Option[String],
        pathFilter: Option[PathFilter],
        limit: Int
    ): AppliedFragment = {
      val base =
        sql"""SELECT repo_owner, repo_name, relative_path, commit_sha, source_uri
                FROM (
                  SELECT DISTINCT ON (r.id, doc.relative_path)
                         r.ghe_org          AS repo_owner,
                         r.ghe_name         AS repo_name,
                         doc.relative_path  AS relative_path,
                         s.commit_sha       AS commit_sha,
                         doc.source_uri     AS source_uri,
                         lower(r.ghe_org)   AS sort_org,
                         lower(r.ghe_name)  AS sort_name
                    FROM source_text_search sts
                    JOIN document doc ON doc.source_text_id = sts.source_text_id
                    JOIN snapshot s   ON s.id = doc.snapshot_id
                    JOIN repo r       ON r.id = s.repo_id
                   WHERE s.status = 'ready'
                     AND s.kind = 'branch_head'
                     AND s.ref = 'refs/heads/' || r.default_branch
                     AND doc.source_uri IS NOT NULL
                     AND ${RepoAccess.visible("r")}"""
          .apply(access)

      val contentClause = predicateFragment(predicate, caseSensitiveSql) match {
        case Some(frag) => sql" AND (".apply(skunk.Void) |+| frag |+| sql")".apply(skunk.Void)
        case None       => AppliedFragment.empty
      }

      val repoClause = repository match {
        case Some((owner, name)) =>
          sql" AND lower(r.ghe_org) = lower($text) AND lower(r.ghe_name) = lower($text)"
            .apply((owner, name))
        case None => AppliedFragment.empty
      }

      val excludeClause = excludeRepository match {
        case Some(excluded) =>
          sql" AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM $text".apply(excluded)
        case None => AppliedFragment.empty
      }

      val pathClause = pathFilter match {
        case Some(PathFilter.Substring(escaped)) =>
          sql" AND doc.relative_path ILIKE '%' || $text || '%' ESCAPE '\'".apply(escaped)
        case Some(PathFilter.Glob(pat, false)) =>
          sql" AND doc.relative_path ILIKE $text ESCAPE '\'".apply(pat)
        case Some(PathFilter.Glob(pat, true)) =>
          sql" AND (doc.relative_path ILIKE $text ESCAPE '\' OR doc.relative_path ILIKE '%/' || $text ESCAPE '\')"
            .apply((pat, pat))
        case None => AppliedFragment.empty
      }

      val suffix =
        sql"""     ORDER BY r.id, doc.relative_path, s.indexed_at DESC NULLS LAST, s.id DESC
                ) deduped
               ORDER BY sort_org, sort_name, relative_path
               LIMIT $int4""".apply(limit)

      base |+| contentClause |+| repoClause |+| excludeClause |+| pathClause |+| suffix
    }

    private def predicateFragment(
        predicate: LiteralPredicate,
        caseSensitive: Boolean
    ): Option[AppliedFragment] =
      predicate match {
        case LiteralPredicate.All        => None
        case LiteralPredicate.Lit(value) =>
          val escaped = escapeLike(value)
          val frag    =
            if caseSensitive then
              sql"sts.content LIKE '%' || $text || '%' ESCAPE '\'".apply(escaped)
            else sql"sts.content ILIKE '%' || $text || '%' ESCAPE '\'".apply(escaped)
          Some(frag)
        case LiteralPredicate.And(terms) =>
          val parts = terms.flatMap(predicateFragment(_, caseSensitive))
          joinWith(parts, sql" AND ".apply(skunk.Void))
        case LiteralPredicate.Or(branches) =>
          val parts = branches.map(predicateFragment(_, caseSensitive))
          if parts.contains(None) then None
          else joinWith(parts.flatten, sql" OR ".apply(skunk.Void))
      }

    private def joinWith(
        parts: List[AppliedFragment],
        sep: AppliedFragment
    ): Option[AppliedFragment] =
      parts match {
        case Nil           => None
        case single :: Nil => Some(single)
        case head :: tail  =>
          val combined = tail.foldLeft(head)((acc, next) => acc |+| sep |+| next)
          Some(sql"(".apply(skunk.Void) |+| combined |+| sql")".apply(skunk.Void))
      }
  }
}
