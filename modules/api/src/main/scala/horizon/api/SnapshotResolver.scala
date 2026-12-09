package horizon.api

import java.time.Instant

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import zio.query.ZQuery

import horizon.db.*
import horizon.scip.RepoId

final case class Snapshot(
    commitSha: String,
    /** `RELEASE` keeps definitions only (spec §3): no references, and a document's
      * occurrences are just its definitions.
      */
    kind: GqlSnapshotKind,
    /** The git ref CI indexed it from: `refs/heads/...` or `refs/tags/...`. */
    ref: String,
    /** The tag a `BRANCH_HEAD` is also the release of (ADR 0050); null for every other
      * snapshot, a `RELEASE` included, whose tag is its `ref`.
      */
    releaseRef: Option[String],
    indexedAt: Option[Instant],
    /** What indexed it, one entry per index its upload merged (ADR 0049). For display:
      * nothing is looked up by a tool.
      */
    tools: List[ToolInfo],
    tree: TreeArgs => ZQuery[ViewerContext, Throwable, List[TreeEntry]],
    /** Each of `paths`' `tree`, in the order asked: every directory above a file, say. */
    trees: TreesArgs => ZQuery[ViewerContext, Throwable, List[TreeListing]],
    /** Indexed file paths containing `query`, case-insensitively, shortest first. */
    files: FilesArgs => ZQuery[ViewerContext, Throwable, List[String]],
    document: DocumentArgs => ZQuery[ViewerContext, Throwable, Option[Document]],
    /** The indexed files among `paths`, in the order asked; a path with no indexed file is
      * left out.
      */
    documents: DocumentsArgs => ZQuery[ViewerContext, Throwable, List[Document]],
    provides: ZQuery[ViewerContext, Throwable, List[Package]],
    consumes: ZQuery[ViewerContext, Throwable, List[Package]],
    sentinelRatio: Float,
    warnings: ZQuery[ViewerContext, Throwable, List[SnapshotWarning]]
)

/** A row from `snapshot` plus the identity its `Document`/`TreeEntry` children need. */
final case class SnapshotRow(
    id: SnapshotId,
    repoId: RepoId,
    repoOrg: String,
    repoName: String,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    releaseRef: Option[String],
    tools: List[ToolInfo],
    indexedAt: Option[Instant],
    sentinelRatio: Option[Double]
)

/** What every statement that reads a `snapshot` row for the API selects beside its own
  * columns: the tag it is also the release of (ADR 0050), and its tools (ADR 0049) as two
  * parallel arrays, which is how Skunk carries a list in one row.
  */
object SnapshotColumns {

  /** `release_ref` and the two tool arrays of the snapshot aliased `alias`. */
  def of(alias: String): String =
    s"""$alias.release_ref,
        ARRAY(SELECT t.name FROM snapshot_tool t WHERE t.snapshot_id = $alias.id
               ORDER BY t.name, t.version),
        ARRAY(SELECT t.version FROM snapshot_tool t WHERE t.snapshot_id = $alias.id
               ORDER BY t.name, t.version)"""

  val decoder: skunk.Decoder[(Option[String], List[ToolInfo])] =
    (text.opt *: _text *: _text).map { case (releaseRef, names, versions) =>
      (releaseRef, names.flattenTo(List).zip(versions.flattenTo(List)).map(ToolInfo.apply))
    }
}

object SnapshotResolver {

  def build(row: SnapshotRow, env: Env): Snapshot =
    Snapshot(
      commitSha = row.commitSha,
      kind = Mappings.snapshotKind(row.kind),
      ref = row.ref,
      releaseRef = row.releaseRef,
      indexedAt = row.indexedAt,
      tools = row.tools,
      tree = args => treeQuery(row, args, env),
      trees = args => treesQuery(row, args, env),
      files = args => filesQuery(row, args, env),
      document = args => documentQuery(row, args, env),
      documents = args => documentsQuery(row, args, env),
      provides = packagesQuery(row.id, Statements.provides, env),
      consumes = packagesQuery(row.id, Statements.consumes, env),
      sentinelRatio = row.sentinelRatio.map(_.toFloat).getOrElse(0.0f),
      warnings = warningsQuery(row.id, env)
    )

  private def documentHandle(row: SnapshotRow, document: DocumentRow): DocumentHandle =
    DocumentHandle(
      documentId = document.id,
      snapshotId = row.id,
      repoId = row.repoId,
      repoOrg = row.repoOrg,
      repoName = row.repoName,
      commitSha = row.commitSha,
      ref = row.ref,
      relativePath = document.relativePath,
      language = document.language,
      occurrenceBlobUri = document.occurrenceBlobUri,
      sourceUri = document.sourceUri,
      tracked = document.tracked
    )

  private def documentQuery(
      row: SnapshotRow,
      args: DocumentArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Document]] =
    ZQuery
      .fromZIO(Bridge.task(fetchDocument(env, row.id, args.path))(using env.resources.runner))
      .map(_.map(document => DocumentResolver.build(documentHandle(row, document), env)))

  /** One statement for every path, then a `Document` per row: their `text` and occurrence
    * fields batch through the DataSources as any fan-out does.
    */
  private def documentsQuery(
      row: SnapshotRow,
      args: DocumentsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Document]] =
    ZQuery
      .fromZIO(Bridge.task(fetchDocuments(env, row.id, args.paths))(using env.resources.runner))
      .map(_.map(document => DocumentResolver.build(documentHandle(row, document), env)))

  private def fetchDocuments(
      env: Env,
      snapshot: SnapshotId,
      paths: List[String]
  ): IO[List[DocumentRow]] = {
    val wanted = paths.distinct
    if wanted.size > DocumentsArgs.MaxPaths then
      IO.raiseError(
        GraphQLError(s"documents accepts at most ${DocumentsArgs.MaxPaths} paths")
      )
    else if wanted.isEmpty then IO.pure(Nil)
    else
      env.resources.pool
        .use(session =>
          session.execute(Statements.documentsByPaths(wanted.size))((snapshot, wanted))
        )
        .map { rows =>
          val byPath = rows.map(document => document.relativePath -> document).toMap
          wanted.flatMap(byPath.get)
        }
  }

  /** A one-level directory listing under `path` (spec §6: a plain list, not a connection —
    * a repository's file tree is not the "no unbounded list" concern a reference list is).
    * Capped defensively regardless, since nothing else here bounds it.
    */
  private def treeQuery(
      row: SnapshotRow,
      args: TreeArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[TreeEntry]] =
    ZQuery.fromZIO(
      Bridge.task(
        fetchTrees(env, row.id, List(args.path.getOrElse(""))).map(_.flatMap(_.entries))
      )(using env.resources.runner)
    )

  private def treesQuery(
      row: SnapshotRow,
      args: TreesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[TreeListing]] =
    ZQuery.fromZIO(Bridge.task(fetchTrees(env, row.id, args.paths))(using env.resources.runner))

  /** Every directory of `paths` in one statement, each listed as `tree` lists one. */
  private def fetchTrees(
      env: Env,
      snapshot: SnapshotId,
      paths: List[String]
  ): IO[List[TreeListing]] = {
    val wanted = paths.distinct
    // A directory's prefix: what its documents' paths start with, the root's empty.
    def prefixOf(path: String): String =
      if path.isEmpty || path.endsWith("/") then path else s"$path/"
    val prefixes = wanted.map(prefixOf).distinct
    if wanted.size > TreesArgs.MaxPaths then
      IO.raiseError(GraphQLError(s"trees accepts at most ${TreesArgs.MaxPaths} paths"))
    else if wanted.isEmpty then IO.pure(Nil)
    else
      env.resources.pool
        .use(session =>
          session.execute(Statements.treeEntries(prefixes.size))(
            (prefixes.map(prefix => (prefix, s"${escapeLike(prefix)}%")), snapshot)
          )
        )
        .map { rows =>
          val byPrefix = rows.groupMap(_._1) { case (prefix, name, isDir) =>
            TreeEntry(prefix + name, isDir)
          }
          wanted.map(path => TreeListing(path, byPrefix.getOrElse(prefixOf(path), Nil)))
        }
  }

  /** `Snapshot.files`: a path search over one snapshot's `document` rows, which the
    * `(snapshot_id, relative_path)` unique index narrows to the snapshot first. Shortest
    * paths first, so `Foo.java` ranks above `FooBarImpl.java`; a query too short to say
    * anything returns nothing, as `searchSymbols` does.
    */
  private def filesQuery(
      row: SnapshotRow,
      args: FilesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[String]] = {
    val query = args.query.trim
    if query.length < FilesArgs.MinQueryLength then ZQuery.succeed(Nil)
    else
      ZQuery.fromZIO(
        Bridge.task(
          env.resources.pool.use(session =>
            session.execute(Statements.pathsMatching)(
              (row.id, escapeLike(query), Pagination.pageSize(args.first))
            )
          )
        )(using env.resources.runner)
      )
  }

  // A literal `%` or `_` inside a directory/file name (e.g. "100%_done/") must match
  // literally in `treeEntries`'s LIKE prefix, not act as a wildcard — same escaping
  // SymbolSearch applies to its own pattern input.
  private def escapeLike(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

  private def fetchDocument(env: Env, snapshot: SnapshotId, path: String): IO[Option[DocumentRow]] =
    env.resources.pool.use(session => session.option(Statements.documentByPath)((snapshot, path)))

  private def packagesQuery(
      snapshot: SnapshotId,
      statement: skunk.Query[SnapshotId, Package],
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Package]] =
    ZQuery.fromZIO(
      Bridge.task(env.resources.pool.use(session => session.execute(statement)(snapshot)))(using
        env.resources.runner
      )
    )

  private def warningsQuery(
      snapshot: SnapshotId,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[SnapshotWarning]] =
    ZQuery.fromZIO(
      Bridge.task(
        env.resources.pool.use(session => session.execute(Statements.warnings)(snapshot))
      )(using env.resources.runner)
    )

  private final case class DocumentRow(
      id: DocumentId,
      relativePath: String,
      language: Option[String],
      occurrenceBlobUri: Option[String],
      sourceUri: Option[String],
      tracked: Option[Boolean]
  )

  private object Statements {
    private val documentRowDecoder: skunk.Decoder[DocumentRow] =
      (Codecs.documentId *: text *: text.opt *: text.opt *: text.opt *: bool.opt).map {
        case (id, path, language, blobUri, sourceUri, tracked) =>
          DocumentRow(id, path, language, blobUri, sourceUri, tracked)
      }

    val documentByPath: skunk.Query[(SnapshotId, String), DocumentRow] =
      sql"""SELECT id, relative_path, language, occurrence_blob_uri, source_uri, tracked
              FROM document WHERE snapshot_id = ${Codecs.snapshotId} AND relative_path = $text"""
        .query(documentRowDecoder)

    def documentsByPaths(size: Int): skunk.Query[(SnapshotId, List[String]), DocumentRow] =
      sql"""SELECT id, relative_path, language, occurrence_blob_uri, source_uri, tracked
              FROM document WHERE snapshot_id = ${Codecs.snapshotId}
               AND relative_path IN (${text.list(size)})"""
        .query(documentRowDecoder)

    /** Distinct immediate children under each of `size` prefixes, each given with its LIKE
      * pattern, as `(prefix, name, is_directory)`. Each prefix is capped on its own, after
      * collapsing descendants, so a large subdirectory cannot crowd out siblings that sort
      * after it.
      */
    def treeEntries(
        size: Int
    ): skunk.Query[(List[(String, String)], SnapshotId), (String, String, Boolean)] = {
      val prefixes: skunk.Encoder[List[(String, String)]] = (text *: text).values.list(size)
      sql"""SELECT asked.prefix, listed.name, listed.is_directory
            FROM (VALUES $prefixes) AS asked(prefix, pattern)
            CROSS JOIN LATERAL (
              SELECT DISTINCT
                CASE
                  WHEN slash = 0 THEN remainder
                  ELSE left(remainder, slash - 1)
                END AS name,
                slash > 0 AS is_directory
              FROM (
                SELECT
                  remainder,
                  strpos(remainder, '/') AS slash
                FROM (
                  SELECT substr(relative_path, char_length(asked.prefix) + 1) AS remainder
                  FROM document
                  WHERE snapshot_id = ${Codecs.snapshotId}
                    AND relative_path LIKE asked.pattern ESCAPE '\'
                ) under
                WHERE remainder <> ''
              ) split
              ORDER BY name, is_directory
              LIMIT 2000
            ) listed
            ORDER BY asked.prefix, listed.name, listed.is_directory"""
        .query(text *: text *: bool)
    }

    val pathsMatching: skunk.Query[(SnapshotId, String, Int), String] =
      sql"""SELECT relative_path FROM document
             WHERE snapshot_id = ${Codecs.snapshotId}
               AND relative_path ILIKE '%' || $text || '%' ESCAPE '\'
             ORDER BY length(relative_path), relative_path
             LIMIT $int4"""
        .query(text)

    val provides: skunk.Query[SnapshotId, Package] =
      sql"""SELECT p.name, p.version FROM package_provided_by pb
              JOIN package p ON p.id = pb.package_id
             WHERE pb.snapshot_id = ${Codecs.snapshotId}"""
        .query(text *: text)
        .map { case (name, version) => Package(name, version) }

    val consumes: skunk.Query[SnapshotId, Package] =
      sql"""SELECT p.name, p.version FROM package_consumed_by pc
              JOIN package p ON p.id = pc.package_id
             WHERE pc.snapshot_id = ${Codecs.snapshotId}"""
        .query(text *: text)
        .map { case (name, version) => Package(name, version) }

    val warnings: skunk.Query[SnapshotId, SnapshotWarning] =
      sql"""SELECT kind, detail FROM snapshot_warning WHERE snapshot_id = ${Codecs.snapshotId}
             ORDER BY id"""
        .query(text *: text)
        .map { case (kind, detail) => SnapshotWarning(kind, detail) }
  }
}
