package horizon.mcp

import cats.effect.IO
import cats.effect.syntax.all.*
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{ACursor, Decoder, Json, JsonObject}

import horizon.client.GraphQLClient.{at, decode}
import horizon.client.{GraphQLClient, LineMap, RepoSlug}
import horizon.mcp.tools.*
import horizon.queries.{McpQueries, PersistedQuery}

/** A tool call the model got wrong: a malformed argument, or something that does not
  * exist. Its message is what the model reads, so it says what to do instead.
  */
final case class ToolInputError(message: String) extends RuntimeException(message)

/** The tools of `horizon-tools.smithy` over Horizon's GraphQL API, through the persisted
  * queries of [[McpQueries]]. Horizon numbers lines and characters from 0 with end-exclusive
  * ranges; the tools number both from 1 with inclusive ends, as the files the model reads
  * elsewhere are numbered, and every conversion happens here.
  *
  * With a [[Checkout]], a call about its repository with no `revision` is answered from the
  * newest indexed ancestor of its `HEAD`, and the lines of `at` and `symbols_at` are the
  * checkout's, translated to the indexed file's and back (ADR 0011).
  */
object AgentTools {

  /** Per page: the API's ceiling (`Pagination.MaxPageSize`). */
  private val PageSize: Int = 200

  private val MaxLocations: Int   = 1000
  private val MaxPages: Int       = 50
  private val MaxSymbolLines: Int = 200

  /** read_file's default and maximum window sizes. */
  val DefaultReadLines: Int = 2000
  val MaxReadLines: Int     = 4000

  /** read_files' limits: files per call, lines per call, and requests in flight. The files
    * stay under the API's `DocumentsArgs.MaxPaths` per snapshot.
    */
  val MaxReadFiles: Int          = 50
  val MaxReadFilesLines: Int     = 10000
  private val MaxReadGroups: Int = 4

  def instance(graphql: GraphQLClient[IO], checkout: Option[Checkout[IO]]): HorizonTools[IO] =
    new HorizonTools[IO] {

      def searchSymbols(query: String, limit: Int): IO[SearchSymbolsOutput] =
        graphql
          .run(
            McpQueries.SearchAllSymbols,
            JsonObject("query" -> query.asJson, "first" -> limit.max(1).min(100).asJson)
          )
          .flatMap(data =>
            decode[List[SymbolHit]](data.downField("searchSymbols").downField("nodes"))
          )
          .map(SearchSymbolsOutput(_))

      def searchText(
          query: String,
          regex: Boolean,
          caseSensitive: Boolean,
          limit: Int,
          repository: Option[String],
          excludeRepository: Option[String],
          path: Option[String]
      ): IO[SearchTextOutput] =
        for {
          _ <- ToolInputError("query must be at least 3 characters")
                 .raiseError[IO, Unit]
                 .whenA(query.trim.length < 3)
          repo    <- repository.traverse(slug)
          exclude <- exclusion(excludeRepository)
          data    <- graphql.run(
                    McpQueries.SearchText,
                    JsonObject(
                      "query"         -> query.asJson,
                      "regex"         -> regex.asJson,
                      "caseSensitive" -> caseSensitive.asJson,
                      "repository"    -> repo.fold(Json.Null)(repoRefJson),
                      "exclude"       -> exclude.fold(Json.Null)(repoRefJson),
                      "path"          -> path.map(_.trim).filter(_.nonEmpty).asJson,
                      "first"         -> limit.max(1).min(PageSize).asJson
                    )
                  )
          out <- decode[SearchTextOutput](data.downField("searchText"))
        } yield out

      def describeSymbol(
          symbol: Option[String],
          in: Option[SymbolScope],
          at: Option[FilePosition]
      ): IO[DescribeSymbolOutput] =
        target(symbol, in, at)
          .flatMap(symbolOf(_, McpQueries.Symbol, McpQueries.SymbolAt, JsonObject.empty))
          .flatMap(decode[DescribeSymbolOutput])

      def findReferences(
          limit: Int,
          symbol: Option[String],
          in: Option[SymbolScope],
          at: Option[FilePosition],
          excludeRepository: Option[String]
      ): IO[FindReferencesOutput] =
        (target(symbol, in, at), exclusion(excludeRepository)).flatMapN { (named, exclude) =>
          val cap = limit.max(1).min(MaxLocations)
          // Resolve checkout ancestry, file text, and line map once before paginating so
          // multi-page walks do not repeat JGit/GraphQL/HistogramDiff work per page.
          resolveTarget(named).flatMap { resolved =>
            def loop(
                after: Option[String],
                pages: Int,
                files: Vector[FileReferenceCount],
                locations: Vector[Location]
            ): IO[FindReferencesOutput] = {
              val first = (cap - locations.size).min(PageSize).max(1)
              queryTarget(
                resolved,
                McpQueries.References,
                McpQueries.ReferencesAt,
                page(first, after, exclude)
              )
                .map(_.downField("references"))
                .flatMap { refs =>
                  for {
                    totalCount <- decode[Int](refs.downField("totalCount"))
                    pageFiles  <- decode[List[FileReferenceCount]](refs.downField("groups"))
                    nodes      <- decode[List[Location]](refs.downField("nodes"))
                    next       <- nextPage(refs)
                    allFiles    = files ++ pageFiles
                    all         = locations ++ nodes
                    result     <-
                      if all.size > cap then
                        IO.pure(done(totalCount, allFiles, all.take(cap), truncated = true))
                      else
                        next match {
                          case Some(cursor)
                              if all.size < cap && nodes.nonEmpty && !after.contains(cursor) &&
                                pages < MaxPages =>
                            loop(Some(cursor), pages + 1, allFiles, all)
                          case Some(_) => IO.pure(done(totalCount, allFiles, all, truncated = true))
                          case None    =>
                            IO.pure(done(totalCount, allFiles, all, truncated = false))
                        }
                  } yield result
                }
            }

            loop(None, 1, Vector.empty, Vector.empty)
          }
        }

      /** Only the files the returned locations are in, so the counts describe the list. */
      private def done(
          total: Int,
          files: Vector[FileReferenceCount],
          locations: Vector[Location],
          truncated: Boolean
      ): FindReferencesOutput = {
        val kept = locations.map(l => (l.repository, l.path)).toSet
        FindReferencesOutput(
          totalCount = total,
          files = files.filter(f => kept.contains((f.repository, f.path))).toList,
          locations = locations.toList,
          truncated = truncated
        )
      }

      def findImplementations(
          limit: Int,
          symbol: Option[String],
          in: Option[SymbolScope],
          at: Option[FilePosition],
          excludeRepository: Option[String]
      ): IO[FindImplementationsOutput] =
        (target(symbol, in, at), exclusion(excludeRepository)).flatMapN { (named, exclude) =>
          val cap = limit.max(1).min(MaxLocations)
          resolveTarget(named).flatMap { resolved =>
            def loop(
                after: Option[String],
                pages: Int,
                acc: Vector[Location]
            ): IO[FindImplementationsOutput] = {
              val first = (cap - acc.size).min(PageSize).max(1)
              queryTarget(
                resolved,
                McpQueries.Implementations,
                McpQueries.ImplementationsAt,
                page(first, after, exclude)
              )
                .map(_.downField("implementations"))
                .flatMap { impls =>
                  (decode[List[Location]](impls.downField("nodes")), nextPage(impls)).flatMapN {
                    (nodes, next) =>
                      val all = acc ++ nodes
                      if all.size > cap then
                        IO.pure(FindImplementationsOutput(all.take(cap).toList, truncated = true))
                      else
                        next match {
                          case Some(cursor)
                              if all.size < cap && nodes.nonEmpty && !after.contains(cursor) &&
                                pages < MaxPages =>
                            loop(Some(cursor), pages + 1, all)
                          case Some(_) =>
                            IO.pure(FindImplementationsOutput(all.toList, truncated = true))
                          case None =>
                            IO.pure(FindImplementationsOutput(all.toList, truncated = false))
                        }
                  }
                }
            }
            loop(None, 1, Vector.empty)
          }
        }

      def symbolsAt(
          repository: String,
          path: String,
          line: Int,
          revision: Option[String],
          endLine: Option[Int]
      ): IO[SymbolsAtOutput] = {
        val last = endLine.getOrElse(line)
        for {
          repo <- slug(repository)
          _    <- ToolInputError("line must be 1 or more").raiseError[IO, Unit].whenA(line < 1)
          _    <- ToolInputError(s"endLine ($last) is before line ($line)")
                 .raiseError[IO, Unit]
                 .whenA(last < line)
          _ <- ToolInputError(s"at most $MaxSymbolLines lines in one call")
                 .raiseError[IO, Unit]
                 .whenA(last - line >= MaxSymbolLines)
          answer <- answering(repo, revision)
          out    <- answer.checkout match {
                   case None =>
                     occurrences(repo, answer.revision, path, line - 1, last - 1).map {
                       (commit, partial, found) =>
                         SymbolsAtOutput(commit, checkout = false, partial, found)
                     }
                   case Some(local) =>
                     lineMap(local, repo, answer.revision, path).flatMap { (commit, map) =>
                       val indexed = (line - 1 to last - 1).flatMap(map.toSnapshot)
                       if indexed.isEmpty then IO.raiseError(changedLines(path, line, last, commit))
                       else
                         occurrences(repo, Some(commit), path, indexed.min, indexed.max).map {
                           (commit, partial, found) =>
                             val onDisk = found
                               .flatMap(onCheckout(map, _))
                               .filter(o => o.line >= line && o.line <= last)
                             SymbolsAtOutput(commit, checkout = true, partial, onDisk)
                         }
                     }
                 }
        } yield out
      }

      /** The occurrences on the 0-based `[first, last]`, with the commit and whether the
        * file has only its definitions.
        */
      private def occurrences(
          repo: RepoSlug,
          revision: Option[String],
          path: String,
          first: Int,
          last: Int
      ): IO[(String, Boolean, List[Occurrence])] =
        for {
          data <- graphql.run(
                    McpQueries.DocumentOccurrences,
                    fileVars(repo, revision, path)
                      .add("startLine", first.asJson)
                      .add("endLine", last.asJson)
                  )
          snapshot <- snapshotOf(data, repo.render, revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          document <- at(snapshot, "document").liftTo[IO](noFile(repo.render, path, commit))
          partial  <- decode[Boolean](document.downField("definitionsOnly"))
          found    <- decode[List[Occurrence]](document.downField("occurrences"))
        } yield (commit, partial, found.filterNot(_.symbol.startsWith("local ")))

      /** Which commit a call about `repo` at `revision` is answered from: the checkout's
        * newest indexed ancestor when `repo` is the checkout's and no revision is named, the
        * default branch when none of its ancestry is indexed.
        */
      private def answering(repo: RepoSlug, revision: Option[String]): IO[Answering] =
        checkout.filter(local => revision.isEmpty && local.repository.sameAs(repo)) match {
          case None        => IO.pure(Answering(revision, None))
          case Some(local) => nearest(local).map(Answering(_, Some(local)))
        }

      private def nearest(local: Checkout[IO]): IO[Option[String]] =
        local.ancestry.flatMap {
          case Nil     => IO.none
          case commits =>
            graphql
              .run(
                McpQueries.NearestSnapshot,
                JsonObject(
                  "owner"   -> local.repository.owner.asJson,
                  "name"    -> local.repository.name.asJson,
                  "commits" -> commits.asJson
                )
              )
              .flatMap(data =>
                at(data, "repository", "nearestSnapshot", "commitSha").traverse(decode[String])
              )
        }

      /** The commit the indexed `path` was read at, and the map from the checkout's file to
        * it; the identity when the file is not on disk.
        */
      private def lineMap(
          local: Checkout[IO],
          repo: RepoSlug,
          revision: Option[String],
          path: String
      ): IO[(String, LineMap)] =
        for {
          data     <- graphql.run(McpQueries.FileText, fileVars(repo, revision, path))
          snapshot <- snapshotOf(data, repo.render, revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          document <- at(snapshot, "document").liftTo[IO](noFile(repo.render, path, commit))
          text     <- decode[String](document.downField("text"))
          onDisk   <- local.read(path)
        } yield (
          commit,
          // When the snapshot has no stored text (`missing_source_text`), fall back to the
          // identity map rather than diffing `""` against the file on disk and claiming
          // every line changed.
          if text.isEmpty then LineMap.identity
          else onDisk.fold(LineMap.identity)(LineMap.between(text, _))
        )

      def readFile(
          repository: String,
          path: String,
          startLine: Int,
          revision: Option[String],
          endLine: Option[Int]
      ): IO[ReadFileOutput] = {
        val first = startLine.max(1)
        for {
          repo <- slug(repository)
          _    <- endLine.traverse_ { end =>
                 ToolInputError(s"endLine ($end) is before startLine ($first)")
                   .raiseError[IO, Unit]
                   .whenA(end < first)
               }
          answer   <- answering(repo, revision)
          data     <- graphql.run(McpQueries.FileText, fileVars(repo, answer.revision, path))
          snapshot <- snapshotOf(data, repository, answer.revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          document <- at(snapshot, "document").liftTo[IO](noFile(repository, path, commit))
          text     <- decode[String](document.downField("text"))
          language <- decode[Option[String]](document.downField("language"))
          lines     = text.linesIterator.toVector
          last      = lastLine(lines, first, endLine)
        } yield ReadFileOutput(
          repository = repo.render,
          commit = commit,
          path = path,
          language = language,
          startLine = first,
          endLine = last.max(first - 1),
          totalLines = lines.size,
          content = numbered(lines, first, last)
        )
      }

      /** One `McpFileTexts` request per repository and revision asked, the groups in
        * parallel. What goes wrong for one file (a malformed request, an unknown repository,
        * a missing file) is that file's `error`; only a failure to reach Horizon fails the
        * call.
        */
      def readFiles(files: List[FileRequest]): IO[ReadFilesOutput] =
        for {
          _ <- ToolInputError("name at least one file").raiseError[IO, Unit].whenA(files.isEmpty)
          _ <-
            ToolInputError(
              s"at most $MaxReadFiles files in one call (${files.size} asked); read the rest in another call"
            ).raiseError[IO, Unit]
              .whenA(files.size > MaxReadFiles)
          parsed  = files.zipWithIndex.map((request, index) => wanted(request, index))
          refused = parsed.collect { case Left(failed) => failed }
          groups  = parsed
                     .collect { case Right(want) => want }
                     .groupBy(want =>
                       (
                         want.repo.owner.toLowerCase,
                         want.repo.name.toLowerCase,
                         want.request.revision
                       )
                     )
                     .values
                     .toList
          read <- groups.parTraverseN(MaxReadGroups)(readGroup)
        } yield {
          val byIndex = (refused ++ read.flatten).toMap
          ReadFilesOutput(withinBudget(files.indices.toList.flatMap(byIndex.get)))
        }

      /** The files of one group, all of one repository at one revision. */
      private def readGroup(group: List[Wanted]): IO[List[(Int, FileContent)]] = {
        val repo     = group.head.repo
        val revision = group.head.request.revision
        (for {
          answer <- answering(repo, revision)
          data   <- graphql.run(
                    McpQueries.FileTexts,
                    JsonObject(
                      "owner"    -> repo.owner.asJson,
                      "name"     -> repo.name.asJson,
                      "revision" -> answer.revision.asJson,
                      "paths"    -> group.map(_.path).distinct.asJson
                    )
                  )
          snapshot <- snapshotOf(data, repo.render, answer.revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          texts    <- decode[List[FileText]](snapshot.downField("documents"))
        } yield {
          val byPath = texts.map(text => text.path -> text).toMap
          group.map(want =>
            want.index -> byPath
              .get(want.path)
              .fold(failed(want.request, noFile(repo.render, want.path, commit).message))(
                excerpt(want, commit, _)
              )
          )
        }).recover { case ToolInputError(message) =>
          group.map(want => want.index -> failed(want.request, message))
        }
      }

      def listFiles(
          repository: String,
          path: Option[String],
          revision: Option[String]
      ): IO[ListFilesOutput] =
        for {
          repo   <- slug(repository)
          answer <- answering(repo, revision)
          data   <- graphql.run(
                    McpQueries.Tree,
                    JsonObject(
                      "owner"    -> repo.owner.asJson,
                      "name"     -> repo.name.asJson,
                      "revision" -> answer.revision.asJson,
                      "path"     -> path.map(_.dropWhile(_ == '/')).filter(_.nonEmpty).asJson
                    )
                  )
          snapshot <- snapshotOf(data, repository, answer.revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          entries  <- decode[List[TreeEntry]](snapshot.downField("tree"))
        } yield ListFilesOutput(commit, entries)

      def findFiles(
          repository: String,
          query: String,
          limit: Int,
          revision: Option[String]
      ): IO[FindFilesOutput] =
        for {
          repo <- slug(repository)
          _    <- ToolInputError("query must be at least 2 characters")
                 .raiseError[IO, Unit]
                 .whenA(query.trim.length < 2)
          answer <- answering(repo, revision)
          wanted  = limit.max(1).min(PageSize)
          // One more than wanted, where the API gives as many: it does not say whether
          // more matched, and the one more does.
          data <- graphql.run(
                    McpQueries.Files,
                    JsonObject(
                      "owner"    -> repo.owner.asJson,
                      "name"     -> repo.name.asJson,
                      "revision" -> answer.revision.asJson,
                      "query"    -> query.trim.asJson,
                      "first"    -> (wanted + 1).min(PageSize).asJson
                    )
                  )
          snapshot <- snapshotOf(data, repository, answer.revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          paths    <- decode[List[String]](snapshot.downField("files"))
        } yield FindFilesOutput(
          commit,
          paths.take(wanted),
          // A full page at the API's ceiling may be all there is; that cannot be told.
          truncated = paths.size > wanted || paths.size >= PageSize
        )

      def listSnapshots(repository: String, limit: Int): IO[ListSnapshotsOutput] =
        for {
          repo <- slug(repository)
          data <- graphql.run(
                    McpQueries.Snapshots,
                    JsonObject(
                      "owner" -> repo.owner.asJson,
                      "name"  -> repo.name.asJson,
                      "first" -> limit.max(1).min(100).asJson
                    )
                  )
          found     <- at(data, "repository").liftTo[IO](unknownRepository(repository))
          owner     <- decode[String](found.downField("owner"))
          name      <- decode[String](found.downField("name"))
          branch    <- decode[String](found.downField("defaultBranch"))
          snapshots <- decode[List[SnapshotInfo]](found.downField("snapshots").downField("nodes"))
          local     <- checkout
                     .filter(_.repository.sameAs(repo))
                     .flatTraverse(nearest)
        } yield ListSnapshotsOutput(s"$owner/$name", branch, snapshots, local)

      def findDependents(
          pkg: String,
          excludeTestOnly: Boolean,
          limit: Int,
          version: Option[String],
          atLeast: Option[String],
          below: Option[String]
      ): IO[FindDependentsOutput] =
        IO.raiseWhen(version.isDefined && (atLeast.isDefined || below.isDefined))(
          ToolInputError("Give either version, or a range with atLeast and below, not both.")
        ) *>
          graphql
            .run(
              McpQueries.PackageDependents,
              JsonObject(
                "name"    -> pkg.asJson,
                "version" -> version.asJson,
                "atLeast" -> atLeast.asJson,
                "below"   -> below.asJson,
                // Test only: the one scope the tool lets an agent leave out.
                "excludeScopes" -> Option.when(excludeTestOnly)(List("TEST")).asJson,
                "first"         -> limit.max(1).min(PageSize).asJson
              )
            )
            .flatMap { data =>
              val found = data.downField("packageDependents")
              (
                decode[Int](found.downField("repositoryCount")),
                decode[Int](found.downField("repositoriesWithoutDependencyList")),
                decode[List[DependentInfo]](found.downField("nodes"))
              ).mapN(FindDependentsOutput(_, _, _))
            }

      def listRepositories(limit: Int, query: Option[String]): IO[ListRepositoriesOutput] =
        graphql
          .run(
            McpQueries.Repositories,
            JsonObject("query" -> query.asJson, "first" -> limit.max(1).min(PageSize).asJson)
          )
          .flatMap(data =>
            decode[List[RepositoryInfo]](data.downField("repositories").downField("nodes"))
          )
          .map(ListRepositoriesOutput(_))

      private def repoRefJson(r: RepoSlug): Json =
        Json.obj("owner" -> r.owner.asJson, "name" -> r.name.asJson)

      private def page(
          first: Int,
          after: Option[String],
          exclude: Option[RepoSlug]
      ): JsonObject =
        JsonObject(
          "first"   -> first.asJson,
          "after"   -> after.asJson,
          "exclude" -> exclude.fold(Json.Null)(repoRefJson)
        )

      /** Runs the query for how `named` names its symbol, with `variables` besides, and
        * returns the cursor at the `Symbol` it found.
        */
      private def symbolOf(
          named: Target,
          byText: PersistedQuery,
          byPosition: PersistedQuery,
          variables: JsonObject
      ): IO[ACursor] =
        resolveTarget(named).flatMap(queryTarget(_, byText, byPosition, variables))

      private def resolveTarget(named: Target): IO[ResolvedTarget] =
        named match {
          case Target.Text(symbol, None)                   => IO.pure(ResolvedTarget.Text(symbol, None))
          case Target.Text(symbol, Some((repo, revision))) =>
            // As for `at`: in the checkout's repository, its newest indexed commit.
            answering(repo, revision).map(answer =>
              ResolvedTarget.Text(symbol, Some((repo, answer.revision)))
            )
          case Target.At(repo, position) =>
            answering(repo, position.revision).flatMap { answer =>
              answer.checkout match {
                case None =>
                  IO.pure(
                    ResolvedTarget.At(repo, answer.revision, position, position.line - 1)
                  )
                case Some(local) =>
                  lineMap(local, repo, answer.revision, position.path).flatMap { (commit, map) =>
                    map
                      .toSnapshot(position.line - 1)
                      .liftTo[IO](changedLines(position.path, position.line, position.line, commit))
                      .map(line0 => ResolvedTarget.At(repo, Some(commit), position, line0))
                  }
              }
            }
        }

      private def queryTarget(
          resolved: ResolvedTarget,
          byText: PersistedQuery,
          byPosition: PersistedQuery,
          variables: JsonObject
      ): IO[ACursor] =
        resolved match {
          case ResolvedTarget.Text(symbol, in) =>
            graphql
              .run(
                byText,
                variables
                  .add("text", symbol.asJson)
                  .add(
                    "in",
                    in.fold(Json.Null)((repo, revision) =>
                      Json.obj(
                        "owner"    -> repo.owner.asJson,
                        "name"     -> repo.name.asJson,
                        "revision" -> revision.asJson
                      )
                    )
                  )
              )
              .flatMap(data => at(data, "symbol").liftTo[IO](unknownSymbol(symbol, in)))
          case ResolvedTarget.At(repo, revision, position, line0) =>
            symbolAt(byPosition, variables, repo, revision, position, line0)
        }

      /** The `Symbol` at `position`'s column of the 0-based `line`, at `revision`. */
      private def symbolAt(
          byPosition: PersistedQuery,
          variables: JsonObject,
          repo: RepoSlug,
          revision: Option[String],
          position: FilePosition,
          line: Int
      ): IO[ACursor] = {
        val vars = fileVars(repo, revision, position.path)
          .add("line", line.asJson)
          .add("character", (position.column - 1).asJson)
        for {
          data     <- graphql.run(byPosition, JsonObject.fromIterable(vars.toList ++ variables.toList))
          snapshot <- snapshotOf(data, position.repository, revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          document <- at(snapshot, "document").liftTo[IO](
                        noFile(position.repository, position.path, commit)
                      )
          found <- at(document, "symbol").liftTo[IO](nothingAt(position, commit))
        } yield found
      }

      private def nextPage(connection: ACursor): IO[Option[String]] =
        (
          decode[Boolean](connection.downField("pageInfo").downField("hasNextPage")),
          decode[Option[String]](connection.downField("pageInfo").downField("endCursor"))
        ).mapN((hasNext, cursor) => cursor.filter(_ => hasNext))

      private def snapshotOf(
          data: ACursor,
          repository: String,
          revision: Option[String]
      ): IO[ACursor] =
        at(data, "repository").liftTo[IO](unknownRepository(repository)) >>= { repo =>
          at(repo, "snapshot").liftTo[IO](
            ToolInputError(
              revision.fold(
                s"$repository has no indexed snapshot of its default branch; name a revision — list_snapshots shows the indexed commits and their branches"
              )(rev =>
                s"$repository has no indexed snapshot at $rev; list_snapshots shows the indexed commits"
              )
            )
          )
        }
    }

  /** A read_files request that names a repository and a sane window, with its place in the
    * call.
    */
  private final case class Wanted(
      index: Int,
      request: FileRequest,
      repo: RepoSlug,
      path: String,
      first: Int
  )

  private def wanted(request: FileRequest, index: Int): Either[(Int, FileContent), Wanted] = {
    val first = request.startLine.max(1)
    val repo  = request.repository.trim.split('/').toList match {
      case owner :: name :: Nil if owner.nonEmpty && name.nonEmpty => Right(RepoSlug(owner, name))
      case _                                                       => Left(s"repository must be owner/name, not '${request.repository}'")
    }
    repo
      .flatMap(slug =>
        request.endLine
          .filter(_ < first)
          .map(end => s"endLine ($end) is before startLine ($first)")
          .toLeft(Wanted(index, request, slug, request.path.stripPrefix("/"), first))
      )
      .left
      .map(reason => index -> failed(request, reason))
  }

  private def failed(request: FileRequest, reason: String): FileContent =
    FileContent(repository = request.repository, path = request.path, error = Some(reason))

  private def excerpt(want: Wanted, commit: String, file: FileText): FileContent = {
    val lines = file.text.linesIterator.toVector
    val last  = lastLine(lines, want.first, want.request.endLine)
    FileContent(
      repository = want.repo.render,
      path = want.path,
      commit = Some(commit),
      language = file.language,
      startLine = Some(want.first),
      endLine = Some(last.max(want.first - 1)),
      totalLines = Some(lines.size),
      content = Some(numbered(lines, want.first, last))
    )
  }

  /** The last line a window starting at `first` returns: `endLine` when given, at most
    * [[MaxReadLines]] lines, [[DefaultReadLines]] when not, and never past the file's end.
    */
  private def lastLine(lines: Vector[String], first: Int, endLine: Option[Int]): Int = {
    val maxLast = (first.toLong + MaxReadLines - 1L).min(lines.size.toLong).toInt
    val defLast = (first.toLong + DefaultReadLines - 1L).min(lines.size.toLong).toInt
    endLine.fold(defLast)(_.min(maxLast))
  }

  /** The files in order until [[MaxReadFilesLines]] lines have been returned; each after
    * that is an error naming the budget. The first file is always kept, and is within it
    * anyway, since one window is at most [[MaxReadLines]].
    */
  private def withinBudget(files: List[FileContent]): List[FileContent] =
    files
      .foldLeft((0, Vector.empty[FileContent])) { case ((used, kept), file) =>
        val lines = (file.startLine, file.endLine).mapN((s, e) => (e - s + 1).max(0)).getOrElse(0)
        if used + lines > MaxReadFilesLines then
          (
            used,
            kept :+ FileContent(
              repository = file.repository,
              path = file.path,
              error = Some(
                s"not read: this call already returns $used of its $MaxReadFilesLines lines; read this file in another call, or fewer lines of each (startLine, endLine)"
              )
            )
          )
        else (used + lines, kept :+ file)
      }
      ._2
      .toList

  private final case class FileText(path: String, language: Option[String], text: String)

  private given Decoder[FileText] = Decoder.forProduct3("path", "language", "text")(FileText.apply)

  /** The commit to ask for, and the checkout whose lines the call's are, if any. */
  private final case class Answering(revision: Option[String], checkout: Option[Checkout[IO]])

  private def slug(repository: String): IO[RepoSlug] =
    repository.trim.split('/').toList match {
      case owner :: name :: Nil if owner.nonEmpty && name.nonEmpty =>
        IO.pure(RepoSlug(owner, name))
      case _ => IO.raiseError(ToolInputError(s"repository must be owner/name, not '$repository'"))
    }

  private def exclusion(repository: Option[String]): IO[Option[RepoSlug]] =
    repository.traverse(slug)

  /** How a tool call names its symbol: exactly one of `symbol` and `at`. A `symbol` may
    * come with the repository, and the revision of it, that it is asked about in.
    */
  private enum Target {
    case Text(symbol: String, in: Option[(RepoSlug, Option[String])])
    case At(repo: RepoSlug, position: FilePosition)
  }

  private def target(
      symbol: Option[String],
      in: Option[SymbolScope],
      at: Option[FilePosition]
  ): IO[Target] =
    (symbol.map(_.trim).filter(_.nonEmpty), at) match {
      case (Some(text), None) =>
        in.traverse(scope =>
          slug(scope.repository).map(_ -> scope.revision.map(_.trim).filter(_.nonEmpty))
        ).map(Target.Text(text, _))
      case (None, Some(position)) =>
        for {
          _ <- ToolInputError(
                 "in goes with symbol: at already names its repository"
               ).raiseError[IO, Unit].whenA(in.isDefined)
          repo <- slug(position.repository)
          _    <- ToolInputError("at.line and at.column must be 1 or more")
                 .raiseError[IO, Unit]
                 .whenA(position.line < 1 || position.column < 1)
        } yield Target.At(repo, position)
      case (Some(_), Some(_)) =>
        IO.raiseError(ToolInputError("give either symbol or at, not both"))
      case (None, None) =>
        IO.raiseError(
          ToolInputError(
            "give symbol (a SCIP symbol string) or at (repository, path, line and column of a place the symbol occurs)"
          )
        )
    }

  private def fileVars(repo: RepoSlug, revision: Option[String], path: String): JsonObject =
    JsonObject(
      "owner"    -> repo.owner.asJson,
      "name"     -> repo.name.asJson,
      "revision" -> revision.asJson,
      "path"     -> path.stripPrefix("/").asJson
    )

  private def unknownSymbol(
      symbol: String,
      in: Option[(RepoSlug, Option[String])]
  ): ToolInputError =
    ToolInputError(
      in match {
        case Some((repo, revision)) =>
          val where = revision.fold(repo.render)(rev => s"${repo.render} at $rev")
          s"no symbol $symbol is indexed in $where where you can see it: the repository " +
            "has no indexed snapshot there, or does not have that symbol; list_snapshots " +
            "shows its indexed commits, symbols_at reads a symbol off a line of a file"
        case None if isUnpublished(symbol) =>
          s"$symbol belongs to a repository that publishes no package, or to a package indexed without a version, so its string alone does not say which repository's symbol it is; pass in with it (the repository it came from, as the location it came with names it), or at: the repository, path, line and column of a place it occurs"
        case None =>
          s"no symbol $symbol is indexed where you can see it; search_symbols finds symbols by name, symbols_at reads them off a line"
      }
    )

  /** A symbol of a repository without package coordinates: `scheme manager . . descriptors`
    * (spec §7), or of a package without a version: `scip-go gomod example.com/m . …`, which
    * scip-go writes for a module it could not version. Its string means something only
    * next to the snapshot it occurs in.
    */
  private def isUnpublished(symbol: String): Boolean =
    symbol.split(' ').toList match {
      case _ :: _ :: name :: version :: _ => name == "." || version == "."
      case _                              => false
    }

  private def unknownRepository(repository: String): ToolInputError =
    ToolInputError(
      s"no repository $repository is indexed, or you cannot see it; list_repositories shows those you can"
    )

  private def changedLines(path: String, line: Int, last: Int, commit: String): ToolInputError =
    ToolInputError(
      (if line == last then s"line $line of $path has" else s"lines $line-$last of $path have") +
        s" changed in your checkout since $commit, the indexed commit Horizon answers it from; ask about an unchanged line, or pass revision $commit with that commit's line numbers (read_file shows them)"
    )

  /** An occurrence of the indexed file, numbered as the checkout's file is; `None` when
    * its line has changed since.
    */
  private def onCheckout(map: LineMap, occurrence: Occurrence): Option[Occurrence] =
    map.toBuffer(occurrence.line - 1).map { line =>
      val span = occurrence.endLine - occurrence.line
      occurrence.copy(
        line = line + 1,
        endLine = map.toBuffer(occurrence.endLine - 1).fold(line + 1 + span)(_ + 1)
      )
    }

  private def nothingAt(position: FilePosition, commit: String): ToolInputError =
    ToolInputError(
      s"no symbol occurs at line ${position.line}, column ${position.column} of ${position.path} at $commit; symbols_at lists the symbols on a line with their columns"
    )

  private def noFile(repository: String, path: String, commit: String): ToolInputError =
    ToolInputError(
      s"$repository has no indexed file $path at $commit; list_files shows what is there"
    )

  /** `cat -n`'s layout, the one an agent's own file reader uses. */
  def numbered(lines: Vector[String], first: Int, last: Int): String =
    (first to last).map(n => f"$n%6d\t${lines(n - 1)}").mkString("\n")

  /** SCIP's `SymbolInformation.Kind`, by number, as words. */
  def kindName(kind: Int): Option[String] = Kinds.get(kind)

  private val Kinds: Map[Int, String] = Map(
    1  -> "array",
    2  -> "assertion",
    3  -> "associated type",
    4  -> "attribute",
    5  -> "axiom",
    6  -> "boolean",
    7  -> "class",
    8  -> "constant",
    9  -> "constructor",
    10 -> "data family",
    11 -> "enum",
    12 -> "enum member",
    13 -> "event",
    14 -> "fact",
    15 -> "field",
    16 -> "file",
    17 -> "function",
    18 -> "getter",
    19 -> "grammar",
    20 -> "instance",
    21 -> "interface",
    22 -> "key",
    23 -> "lang",
    24 -> "lemma",
    25 -> "macro",
    26 -> "method",
    27 -> "method receiver",
    28 -> "message",
    29 -> "module",
    30 -> "namespace",
    31 -> "null",
    32 -> "number",
    33 -> "object",
    34 -> "operator",
    35 -> "package",
    36 -> "package object",
    37 -> "parameter",
    38 -> "parameter label",
    39 -> "pattern",
    40 -> "predicate",
    41 -> "property",
    42 -> "protocol",
    43 -> "quasiquoter",
    44 -> "self parameter",
    45 -> "setter",
    46 -> "signature",
    47 -> "subscript",
    48 -> "string",
    49 -> "struct",
    50 -> "tactic",
    51 -> "theorem",
    52 -> "this parameter",
    53 -> "trait",
    54 -> "type",
    55 -> "type alias",
    56 -> "type class",
    57 -> "type family",
    58 -> "type parameter",
    59 -> "union",
    60 -> "value",
    61 -> "variable",
    62 -> "contract",
    63 -> "error",
    64 -> "library",
    65 -> "modifier",
    66 -> "abstract method",
    67 -> "method specification",
    68 -> "protocol method",
    69 -> "pure virtual method",
    70 -> "trait method",
    71 -> "type class method",
    72 -> "accessor",
    73 -> "delegate",
    74 -> "method alias",
    75 -> "singleton class",
    76 -> "singleton method",
    77 -> "static data member",
    78 -> "static event",
    79 -> "static field",
    80 -> "static method",
    81 -> "static property",
    82 -> "static variable",
    84 -> "extension",
    85 -> "mixin",
    86 -> "concept"
  )

  // -------------------------------------------------------------------------------------
  // Decoding the API's answers straight into the tools' output shapes.
  // -------------------------------------------------------------------------------------

  private given Decoder[Location] = Decoder.instance { c =>
    for {
      owner <- c.get[String]("repoOwner")
      name  <- c.get[String]("repoName")
      path  <- c.get[String]("path")
      sha   <- c.get[String]("commitSha")
      range <- c.downField("range").as[Span]
    } yield Location(
      s"$owner/$name",
      path,
      sha,
      range.line,
      range.column,
      range.endLine,
      range.endColumn
    )
  }

  /** A Horizon range (0-based, end-exclusive) as the tools number it (1-based, inclusive):
    * the exclusive 0-based end character is the inclusive 1-based end column.
    */
  private enum ResolvedTarget {
    case Text(symbol: String, in: Option[(RepoSlug, Option[String])])
    case At(repo: RepoSlug, revision: Option[String], position: FilePosition, line0: Int)
  }

  private final case class Span(line: Int, column: Int, endLine: Int, endColumn: Int)

  private given Decoder[Span] =
    Decoder.forProduct4("startLine", "startCharacter", "endLine", "endCharacter") {
      (sl: Int, sc: Int, el: Int, ec: Int) =>
        val startLine = sl + 1
        val startCol  = sc + 1
        if el == sl && ec <= sc then Span(startLine, startCol, startLine, startCol)
        else if el > sl && ec == 0 then Span(startLine, startCol, el, 1)
        else Span(startLine, startCol, el + 1, ec.max(1))
    }

  private given Decoder[SymbolHit] = Decoder.instance { c =>
    (
      c.get[String]("text"),
      c.get[Option[String]]("displayName"),
      c.get[Option[Int]]("kind"),
      c.get[Option[Location]]("definition"),
      precision(c)
    ).mapN((text, name, kind, definition, precision) =>
      SymbolHit(text, name, kind.flatMap(kindName), definition, precision)
    )
  }

  /** `Symbol.resolution`, present only alongside a `definition`. */
  private def precision(symbol: ACursor): Decoder.Result[Option[DefinitionPrecision]] =
    symbol
      .get[Option[String]]("resolution")
      .map(_.flatMap {
        case "EXACT"       => Some(DefinitionPrecision.EXACT)
        case "APPROXIMATE" => Some(DefinitionPrecision.APPROXIMATE)
        case _             => None
      })

  /** A `Relationship` edge: `isImplementation` marks what the symbol implements or
    * overrides; the other kinds (type definition, reference) are not a hierarchy.
    */
  private final case class Related(isImplementation: Boolean, symbol: RelatedSymbol)

  private given Decoder[Related] = Decoder.instance { c =>
    val symbol = c.downField("symbol")
    (
      c.get[Boolean]("isImplementation"),
      (
        symbol.get[String]("text"),
        symbol.get[Option[String]]("displayName"),
        symbol.get[Option[Location]]("definition")
      ).mapN(RelatedSymbol(_, _, _))
    ).mapN(Related(_, _))
  }

  private given Decoder[PackageInfo] =
    Decoder.forProduct2("name", "version")(PackageInfo.apply)

  private given Decoder[DescribeSymbolOutput] = Decoder.instance { c =>
    for {
      text          <- c.get[String]("text")
      displayName   <- c.get[Option[String]]("displayName")
      kind          <- c.get[Option[Int]]("kind")
      signature     <- c.get[Option[String]]("signature")
      documentation <- c.get[List[String]]("documentation")
      pkg           <- c.get[Option[PackageInfo]]("package")
      definition    <- c.get[Option[Location]]("definition")
      resolution    <- precision(c)
      definitions   <- c.get[List[Location]]("definitions")
      related       <- c.get[List[Related]]("relationships")
    } yield DescribeSymbolOutput(
      symbol = text,
      documentation = documentation.filter(_.trim.nonEmpty),
      definitions = definitions,
      supertypes = related.collect { case Related(true, symbol) => symbol },
      displayName = displayName,
      kind = kind.flatMap(kindName),
      signature = signature,
      _package = pkg,
      definition = definition,
      definitionPrecision = resolution
    )
  }

  private given Decoder[FileReferenceCount] = Decoder.instance { c =>
    (
      c.get[String]("repoOwner"),
      c.get[String]("repoName"),
      c.get[String]("path"),
      c.get[Int]("count")
    )
      .mapN((owner, name, path, count) => FileReferenceCount(s"$owner/$name", path, count))
  }

  private given Decoder[Occurrence] = Decoder.instance { c =>
    val symbol = c.downField("symbol")
    for {
      span         <- c.downField("range").as[Span]
      isDefinition <- c.get[Boolean]("isDefinition")
      text         <- symbol.get[String]("text")
      displayName  <- symbol.get[Option[String]]("displayName")
      definition   <- symbol.get[Option[Location]]("definition")
      resolution   <- precision(symbol)
    } yield Occurrence(
      symbol = text,
      isDefinition = isDefinition,
      line = span.line,
      column = span.column,
      endLine = span.endLine,
      endColumn = span.endColumn,
      displayName = displayName,
      definition = definition,
      definitionPrecision = resolution
    )
  }

  private given Decoder[SnapshotInfo] = Decoder.instance { c =>
    (
      c.get[String]("commitSha"),
      c.get[String]("ref"),
      c.get[String]("kind").map {
        case "RELEASE" => SnapshotKind.RELEASE
        case _         => SnapshotKind.BRANCH_HEAD
      },
      c.get[Option[String]]("indexedAt")
    ).mapN(SnapshotInfo(_, _, _, _))
  }

  private given Decoder[TreeEntry] = Decoder.forProduct2("path", "isDirectory")(TreeEntry.apply)

  private given Decoder[ResolvedVersion] = Decoder.instance { c =>
    (c.get[String]("version"), c.get[Option[String]]("scope"))
      .mapN((version, scope) => ResolvedVersion(version, scope.map(_.toLowerCase)))
  }

  private given Decoder[DependentInfo] = Decoder.instance { c =>
    (
      c.get[String]("repoOwner"),
      c.get[String]("repoName"),
      c.get[String]("commitSha"),
      c.get[List[ResolvedVersion]]("resolved")
    ).mapN((owner, name, commit, versions) => DependentInfo(s"$owner/$name", commit, versions))
  }

  private given Decoder[RepositoryInfo] = Decoder.instance { c =>
    (
      c.get[String]("owner"),
      c.get[String]("name"),
      c.get[String]("defaultBranch"),
      c.get[String]("visibility")
    )
      .mapN((owner, name, branch, visibility) =>
        RepositoryInfo(s"$owner/$name", branch, visibility.toLowerCase)
      )
  }

  /** Converts Horizon's 0-based `line` and `column` to the MCP tools' 1-based numbering. */
  private given Decoder[TextMatch] = Decoder.instance { c =>
    for {
      owner   <- c.get[String]("repoOwner")
      name    <- c.get[String]("repoName")
      path    <- c.get[String]("path")
      sha     <- c.get[String]("commitSha")
      line0   <- c.get[Int]("line")
      col0    <- c.get[Int]("column")
      snippet <- c.get[String]("snippet")
    } yield TextMatch(s"$owner/$name", path, sha, line0 + 1, col0 + 1, snippet)
  }

  private given Decoder[SearchTextOutput] = Decoder.instance { c =>
    (
      c.get[List[TextMatch]]("matches"),
      c.get[Boolean]("truncated"),
      c.get[Int]("fileCount")
    ).mapN(SearchTextOutput(_, _, _))
  }
}
