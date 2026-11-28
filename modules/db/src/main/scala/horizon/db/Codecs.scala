package horizon.db

import skunk.Codec
import skunk.codec.all.*

import horizon.scip.{Digest128, RepoId}

/** Skunk codecs for the schema's own types.
  *
  * Everything here is a thin mapping over a builtin, and the point of each one is to make
  * the compiler carry a distinction the database only has as a comment: a `bytea` that is
  * a 128-bit digest, a `bigint` that is a snapshot id, a `text` that is one of five
  * statuses. The decoders fail loudly on a value outside the type, because a row that
  * violates the schema's own CHECK should surface as an error naming the column rather
  * than as a default.
  */
object Codecs {

  /** `bytea`, exactly 16 bytes — the width the schema checks and `Digest128` writes. */
  val digest128: Codec[Digest128] =
    bytea.eimap(Digest128.fromBytes)(_.toBytes)

  val repoId: Codec[RepoId]         = int8.imap(RepoId(_))(_.value)
  val snapshotId: Codec[SnapshotId] = int8.imap(SnapshotId(_))(_.value)
  val documentId: Codec[DocumentId] = int8.imap(DocumentId(_))(_.value)
  val symbolId: Codec[SymbolId]     = int8.imap(SymbolId(_))(_.value)
  val packageId: Codec[PackageId]   = int8.imap(PackageId(_))(_.value)

  val snapshotKind: Codec[SnapshotKind]     = text.eimap(SnapshotKind.fromWireName)(_.wireName)
  val snapshotStatus: Codec[SnapshotStatus] = text.eimap(SnapshotStatus.fromWireName)(_.wireName)
  val visibility: Codec[Visibility]         = text.eimap(Visibility.fromWireName)(_.wireName)
}
