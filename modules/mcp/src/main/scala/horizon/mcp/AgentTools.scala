package horizon.mcp

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{ACursor, Decoder, Json, JsonObject}

import horizon.client.GraphQLClient
import horizon.client.GraphQLClient.{at, decode, decodeAt}
import horizon.mcp.tools.*
import horizon.queries.McpQueries

/** A tool call the model got wrong: a malformed argument, or something that does not
  * exist. Its message is what the model reads, so it says what to do instead.
  */
final case class ToolInputError(message: String) extends RuntimeException(message)

/** The tools of `horizon-tools.smithy` over Horizon's GraphQL API, one persisted query in
  * [[McpQueries]] each (two for nothing). Horizon numbers lines and characters from 0 with
  * end-exclusive ranges; the tools number both from 1 with inclusive ends, as the files the
  * model reads elsewhere are numbered, and every conversion happens here.
  */
object AgentTools {

  /** Per page: the API's ceiling (`Pagination.MaxPageSize`). */
  private val PageSize: Int = 200

  private val MaxLocations: Int   = 1000
  private val MaxSymbolLines: Int = 200

  /** read_file's default window, as much as an agent's own file reader returns at once. */
  val DefaultReadLines: Int = 2000

  def instance(graphql: GraphQLClient[IO]): HorizonTools[IO] =
    new HorizonTools[IO] {

      def searchSymbols(query: String, limit: Int): IO[SearchSymbolsOutput] =
        graphql
          .run(
            McpQueries.SearchSymbols,
            JsonObject("query" -> query.asJson, "first" -> limit.max(1).min(100).asJson)
          )
          .flatMap(data =>
            decode[List[SymbolHit]](data.downField("searchSymbols").downField("nodes"))
          )
          .map(SearchSymbolsOutput(_))

      def describeSymbol(symbol: String): IO[DescribeSymbolOutput] =
        graphql
          .run(McpQueries.Symbol, JsonObject("text" -> symbol.asJson))
          .flatMap(data => decodeAt[DescribeSymbolOutput](at(data, "symbol")))
          .flatMap(_.liftTo[IO](unknownSymbol(symbol)))

      def findReferences(
          symbol: String,
          limit: Int,
          excludeRepository: Option[String]
      ): IO[FindReferencesOutput] =
        exclusion(excludeRepository).flatMap { exclude =>
          val cap = limit.max(1).min(MaxLocations)
          def loop(
              after: Option[String],
              files: Vector[FileReferenceCount],
              locations: Vector[Location]
          ): IO[FindReferencesOutput] =
            graphql
              .run(McpQueries.References, symbolPage(symbol, after, exclude))
              .flatMap(data => connection(data, symbol, "references"))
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
                        case Some(cursor) if all.size < cap =>
                          loop(Some(cursor), allFiles, all)
                        case Some(_) => IO.pure(done(totalCount, allFiles, all, truncated = true))
                        case None    => IO.pure(done(totalCount, allFiles, all, truncated = false))
                      }
                } yield result
              }

          loop(None, Vector.empty, Vector.empty)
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
          symbol: String,
          limit: Int,
          excludeRepository: Option[String]
      ): IO[FindImplementationsOutput] =
        exclusion(excludeRepository).flatMap { exclude =>
          val cap                                                                               = limit.max(1).min(MaxLocations)
          def loop(after: Option[String], acc: Vector[Location]): IO[FindImplementationsOutput] =
            graphql
              .run(McpQueries.Implementations, symbolPage(symbol, after, exclude))
              .flatMap(data => connection(data, symbol, "implementations"))
              .flatMap { impls =>
                (decode[List[Location]](impls.downField("nodes")), nextPage(impls)).flatMapN {
                  (nodes, next) =>
                    val all = acc ++ nodes
                    if all.size > cap then
                      IO.pure(FindImplementationsOutput(all.take(cap).toList, truncated = true))
                    else
                      next match {
                        case Some(cursor) if all.size < cap => loop(Some(cursor), all)
                        case Some(_)                        =>
                          IO.pure(FindImplementationsOutput(all.toList, truncated = true))
                        case None =>
                          IO.pure(FindImplementationsOutput(all.toList, truncated = false))
                      }
                }
              }
          loop(None, Vector.empty)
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
          data <- graphql.run(
                    McpQueries.Occurrences,
                    fileVars(repo, revision, path)
                      .add("startLine", (line - 1).asJson)
                      .add("endLine", (last - 1).asJson)
                  )
          snapshot <- snapshotOf(data, repository, revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          document <- at(snapshot, "document").liftTo[IO](noFile(repository, path, commit))
          found    <- decode[List[Occurrence]](document.downField("occurrences"))
        } yield SymbolsAtOutput(commit, found.filterNot(_.symbol.startsWith("local ")))
      }

      def readFile(
          repository: String,
          path: String,
          startLine: Int,
          revision: Option[String],
          endLine: Option[Int]
      ): IO[ReadFileOutput] =
        for {
          repo     <- slug(repository)
          data     <- graphql.run(McpQueries.FileText, fileVars(repo, revision, path))
          snapshot <- snapshotOf(data, repository, revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          document <- at(snapshot, "document").liftTo[IO](noFile(repository, path, commit))
          text     <- decode[String](document.downField("text"))
          language <- decode[Option[String]](document.downField("language"))
          lines     = text.linesIterator.toVector
          first     = startLine.max(1)
          last      = endLine.getOrElse(first + DefaultReadLines - 1).min(lines.size)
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

      def listFiles(
          repository: String,
          path: Option[String],
          revision: Option[String]
      ): IO[ListFilesOutput] =
        for {
          repo <- slug(repository)
          data <- graphql.run(
                    McpQueries.Tree,
                    JsonObject(
                      "owner"    -> repo.owner.asJson,
                      "name"     -> repo.name.asJson,
                      "revision" -> revision.asJson,
                      "path"     -> path.map(_.stripPrefix("/")).filter(_.nonEmpty).asJson
                    )
                  )
          snapshot <- snapshotOf(data, repository, revision)
          commit   <- decode[String](snapshot.downField("commitSha"))
          entries  <- decode[List[TreeEntry]](snapshot.downField("tree"))
        } yield ListFilesOutput(commit, entries)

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

      private def symbolPage(
          symbol: String,
          after: Option[String],
          exclude: Option[Slug]
      ): JsonObject =
        JsonObject(
          "text"    -> symbol.asJson,
          "first"   -> PageSize.asJson,
          "after"   -> after.asJson,
          "exclude" -> exclude.fold(Json.Null)(r =>
            Json.obj("owner" -> r.owner.asJson, "name" -> r.name.asJson)
          )
        )

      private def connection(data: ACursor, symbol: String, field: String): IO[ACursor] =
        at(data, "symbol", field).liftTo[IO](unknownSymbol(symbol))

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
        at(data, "repository").liftTo[IO](
          ToolInputError(
            s"no repository $repository is indexed, or you cannot see it; list_repositories shows those you can"
          )
        ) >>= { repo =>
          at(repo, "snapshot").liftTo[IO](
            ToolInputError(
              revision.fold(s"$repository has no indexed snapshot of its default branch")(rev =>
                s"$repository has no indexed snapshot at $rev; omit revision for the default branch"
              )
            )
          )
        }
    }

  private final case class Slug(owner: String, name: String) {
    def render: String = s"$owner/$name"
  }

  private def slug(repository: String): IO[Slug] =
    repository.trim.split('/').toList match {
      case owner :: name :: Nil if owner.nonEmpty && name.nonEmpty => IO.pure(Slug(owner, name))
      case _                                                       => IO.raiseError(ToolInputError(s"repository must be owner/name, not '$repository'"))
    }

  private def exclusion(repository: Option[String]): IO[Option[Slug]] = repository.traverse(slug)

  private def fileVars(repo: Slug, revision: Option[String], path: String): JsonObject =
    JsonObject(
      "owner"    -> repo.owner.asJson,
      "name"     -> repo.name.asJson,
      "revision" -> revision.asJson,
      "path"     -> path.stripPrefix("/").asJson
    )

  private def unknownSymbol(symbol: String): ToolInputError =
    ToolInputError(
      s"no symbol $symbol is indexed where you can see it; search_symbols finds symbols by name, symbols_at reads them off a line"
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
  private final case class Span(line: Int, column: Int, endLine: Int, endColumn: Int)

  private given Decoder[Span] =
    Decoder.forProduct4("startLine", "startCharacter", "endLine", "endCharacter")(
      (sl: Int, sc: Int, el: Int, ec: Int) => Span(sl + 1, sc + 1, el + 1, ec)
    )

  private given Decoder[SymbolHit] = Decoder.instance { c =>
    (
      c.get[String]("text"),
      c.get[Option[String]]("displayName"),
      c.get[Option[Int]]("kind"),
      c.get[Option[Location]]("definition")
    ).mapN((text, name, kind, definition) =>
      SymbolHit(text, name, kind.flatMap(kindName), definition)
    )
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
      definitions   <- c.get[List[Location]]("definitions")
    } yield DescribeSymbolOutput(
      symbol = text,
      documentation = documentation.filter(_.trim.nonEmpty),
      definitions = definitions,
      displayName = displayName,
      kind = kind.flatMap(kindName),
      signature = signature,
      _package = pkg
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
    } yield Occurrence(
      symbol = text,
      isDefinition = isDefinition,
      line = span.line,
      column = span.column,
      endLine = span.endLine,
      endColumn = span.endColumn,
      displayName = displayName,
      definition = definition
    )
  }

  private given Decoder[TreeEntry] = Decoder.forProduct2("path", "isDirectory")(TreeEntry.apply)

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
}
