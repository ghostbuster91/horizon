package horizon.api

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.db.*
import horizon.objects.ObjectUri
import horizon.occurrence.OccurrenceBlob
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

/** `Symbol.references` (spec §6): the version-stripped `symbol_key` aggregation, grouped
  * from tier-1 postings (cheap, Postgres-only) with precise `nodes` decoded from tier-2
  * blobs only for the page actually requested — spec §6's own two deliberate shapes for
  * `ReferenceConnection`.
  *
  * `totalCount` is summed in SQL over every visible posting, not just the current page —
  * spec §5's leak-vector example is exactly this number ("reporting '847 references' to a
  * viewer who may only see three of them is itself a disclosure"), so it is filtered by
  * `repo.visibility <> 'private'` the same as every row it is built from.
  */
object ReferencesResolver {

  def forGlobal(
      global: SymbolHandle.Global,
      args: ReferencesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, ReferenceConnection] =
    env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash)).flatMap {
      case None       => ZQuery.succeed(empty)
      case Some(meta) =>
        ZQuery.fromZIO(Bridge.task(fetch(env, meta.symbolKey, args))(using env.resources.ioRuntime))
    }

  val empty: ReferenceConnection =
    ReferenceConnection(
      0,
      Nil,
      Nil,
      PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
    )

  private final case class PostingRow(
      repoId: RepoId,
      org: String,
      name: String,
      documentId: DocumentId,
      path: String,
      blobUri: Option[String],
      refCount: Int
  )

  private def fetch(env: Env, key: Digest128, args: ReferencesArgs): IO[ReferenceConnection] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor)
    env.resources.pool.use { session =>
      for {
        total          <- session.unique(Statements.totalCount)(key)
        rows           <- session.execute(Statements.page)((key, after.getOrElse(-1L), pageSize + 1))
        (page, hasMore) = Pagination.splitOverfetch(rows, pageSize)
        nodes          <- decodeNodes(env, key, page)
      } yield ReferenceConnection(
        totalCount = total,
        groups = page.map(row => FileReferenceGroup(row.org, row.name, row.path, row.refCount)),
        nodes = nodes,
        pageInfo = Pagination.pageInfo(page, hasMore, args.after)(_.documentId.value)
      )
    }
  }

  /** Tier 2, decoded only for the documents on this one page — "fetched only when a file
    * is opened or a reference group is expanded" (spec §3).
    *
    * A posting is keyed by the version-stripped `symbol_key`, so the blob's raw occurrence
    * text may name any version sharing it; matching therefore re-derives each occurrence's
    * own key (parse + hash, scoped to *its* document's repo, per `SymbolKeys`) rather than
    * comparing raw strings.
    */
  private def decodeNodes(env: Env, key: Digest128, page: List[PostingRow]): IO[List[Location]] =
    page.flatTraverse { row =>
      row.blobUri match {
        case None      => IO.pure(Nil)
        case Some(uri) =>
          for {
            parsed <- IO.fromEither(
                        ObjectUri
                          .parse(uri)
                          .left
                          .map(e => IllegalStateException(e.message))
                      )
            bytes   <- env.resources.objects.get(parsed)
            decoded <- IO.fromEither(
                         OccurrenceBlob
                           .decode(bytes)
                           .left
                           .map(e => IllegalStateException(e.toString))
                       )
          } yield decoded.occurrences.toList.flatMap { occurrence =>
            Option.when(occurrenceKey(occurrence.symbol, row.repoId) == key) {
              Location(
                row.org,
                row.name,
                row.path,
                Range(
                  occurrence.range.startLine,
                  occurrence.range.startCharacter,
                  occurrence.range.endLine,
                  occurrence.range.endCharacter
                )
              )
            }
          }
      }
    }

  private def occurrenceKey(rawText: String, repo: RepoId): Digest128 =
    ScipSymbol.parse(rawText) match {
      case Right(global: ScipSymbol.Global) => SymbolKeys.symbolKey(global, repo)
      case _                                => Digest128.sha256(ByteVector.view(rawText.getBytes("UTF-8")))
    }

  private object Statements {
    val totalCount: skunk.Query[Digest128, Int] =
      sql"""SELECT COALESCE(SUM(sd.ref_count), 0)::int
              FROM symbol_document sd
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key = ${Codecs.digest128} AND r.visibility <> 'private'"""
        .query(int4)

    private val pageDecoder: skunk.Decoder[PostingRow] =
      (Codecs.repoId *: text *: text *: Codecs.documentId *: text *: text.opt *: int4).map {
        case (repoId, org, name, documentId, path, blobUri, refCount) =>
          PostingRow(repoId, org, name, documentId, path, blobUri, refCount)
      }

    val page: skunk.Query[(Digest128, Long, Int), PostingRow] =
      sql"""SELECT r.id, r.ghe_org, r.ghe_name, doc.id, doc.relative_path,
                   doc.occurrence_blob_uri, sd.ref_count
              FROM symbol_document sd
              JOIN document doc ON doc.id = sd.document_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key = ${Codecs.digest128}
               AND r.visibility <> 'private'
               AND doc.id > $int8
             ORDER BY doc.id
             LIMIT $int4"""
        .query(pageDecoder)
  }
}

/** `Symbol.implementations` (spec §6): "what implements this" reads `symbol_relationship`
  * backwards — `to_symbol_id = X` with the `is_implementation` bit set — deduplicated
  * across every ready, visible snapshot the edge was recorded in, then each implementor
  * resolved to its best definition the same way `Symbol.definition` is (the "exact" step,
  * via [[Env.definitionDataSource]], so a page of implementors batches exactly like a
  * document's occurrences do).
  */
object ImplementationsResolver {

  def forGlobal(
      global: SymbolHandle.Global,
      args: ImplementationsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, LocationConnection] =
    env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash)).flatMap {
      case None       => ZQuery.succeed(LocationConnection(Nil, emptyPageInfo))
      case Some(meta) =>
        ZQuery
          .fromZIO(
            Bridge.task(fetchImplementors(env, meta.id, args))(using env.resources.ioRuntime)
          )
          .flatMap { case (page, hasMore) =>
            ZQuery
              .foreach(page)(id =>
                env.definitionDataSource
                  .query(DefinitionRequest(id, fromSnapshot = None))
                  .flatMap(LocationBuilder.ofResolved(_, env))
              )
              .map { locations =>
                LocationConnection(
                  locations.flatten,
                  Pagination.pageInfo(page, hasMore, args.after)(_.value)
                )
              }
          }
    }

  private val emptyPageInfo = PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)

  private def fetchImplementors(
      env: Env,
      symbolId: SymbolId,
      args: ImplementationsArgs
  ): IO[(List[SymbolId], Boolean)] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    env.resources.pool
      .use(session => session.execute(Statements.implementors)((symbolId, after, pageSize + 1)))
      .map(rows => Pagination.splitOverfetch(rows, pageSize))
  }

  private object Statements {
    val implementors: skunk.Query[(SymbolId, Long, Int), SymbolId] =
      sql"""SELECT DISTINCT sr.from_symbol_id
              FROM symbol_relationship sr
              JOIN snapshot s ON s.id = sr.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE sr.to_symbol_id = ${Codecs.symbolId}
               AND (sr.flags & 2) <> 0
               AND s.status = 'ready' AND r.visibility <> 'private'
               AND sr.from_symbol_id > $int8
             ORDER BY sr.from_symbol_id
             LIMIT $int4"""
        .query(Codecs.symbolId)
  }
}
