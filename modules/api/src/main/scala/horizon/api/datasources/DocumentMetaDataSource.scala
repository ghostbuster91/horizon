package horizon.api.datasources

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.Bridge
import horizon.db.{Codecs, DocumentId}

/** What a `Location` needs to render that a resolved definition doesn't already carry:
  * the repository's GHE `(org, name)` and the document's repo-relative path. Batched by
  * `document_id` for the same reason `SymbolMetaDataSource` is batched by `symbol_hash` —
  * a view that resolves many symbols' definitions turns many scattered document ids into
  * `Location`s, and that should not be one join per definition.
  */
final case class DocumentMetaRow(org: String, name: String, path: String)

final case class DocumentMetaRequest(documentId: DocumentId)
    extends Request[Throwable, Option[DocumentMetaRow]]

object DocumentMetaDataSource {

  def live(pool: Resource[IO, Session[IO]])(using IORuntime): DataSource[Any, DocumentMetaRequest] =
    DataSource.fromFunctionBatchedZIO("DocumentMeta") { (requests: Chunk[DocumentMetaRequest]) =>
      val ids = requests.map(_.documentId).toList.distinct
      Bridge
        .task(fetch(pool, ids))
        .map(byId => requests.map(request => byId.get(request.documentId)))
    }

  private def fetch(
      pool: Resource[IO, Session[IO]],
      ids: List[DocumentId]
  ): IO[Map[DocumentId, DocumentMetaRow]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else pool.use(session => session.execute(Statements.byId(ids.size))(ids)).map(_.toMap)

  private object Statements {
    def byId(size: Int): skunk.Query[List[DocumentId], (DocumentId, DocumentMetaRow)] =
      sql"""SELECT doc.id, r.ghe_org, r.ghe_name, doc.relative_path
              FROM document doc
              JOIN snapshot s ON s.id = doc.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE doc.id IN (${Codecs.documentId.list(size)})"""
        .query(Codecs.documentId *: text *: text *: text)
        .map { case (id, org, name, path) => id -> DocumentMetaRow(org, name, path) }
  }
}
