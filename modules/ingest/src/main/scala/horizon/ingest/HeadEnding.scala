package horizon.ingest

import skunk.*
import skunk.implicits.*

import horizon.db.{Codecs, SnapshotId}

/** What happens to a snapshot that stops being its ref's head (ADR 0050 decision 2).
  *
  * Three things end a head: a newer snapshot on its ref (`SnapshotWriter`), the ref going
  * away (`RefRetirement`) and idleness (`SnapshotGc`). Each marks a plain head
  * `superseded`. One that carries a release (`release_ref`) stays `ready` and becomes that
  * release: `kind` `release`, the tag as its `ref`, no `release_ref`. Its first
  * `kept_until` is `SnapshotGc`'s to give, on its next pass.
  *
  * One `SET` clause for all three, so that nothing new that ends a head can forget to ask
  * whether it carries a release.
  */
private[ingest] object HeadEnding {

  /** The `SET` clause of an `UPDATE snapshot <alias>`. Every right-hand side reads the row
    * as it was before the update, which is how SQL evaluates a `SET` list.
    */
  def set(alias: String): String =
    s"""status = CASE WHEN $alias.release_ref IS NULL THEN 'superseded' ELSE $alias.status END,
        kind = CASE WHEN $alias.release_ref IS NULL THEN $alias.kind ELSE 'release' END,
        ref = COALESCE($alias.release_ref, $alias.ref),
        release_ref = NULL"""
}

/** Keeps a tag the release of one snapshot of its repository (ADR 0050): "a snapshot names
  * one tag", and a tag names one snapshot. When snapshot `me` becomes a tag's release, by
  * an upload or a mark, whatever held that tag before gives it up, as a tag's previous
  * release always did when the tag moved.
  */
private[ingest] object ReleaseTags {

  /** The tag `me` is the release of, or null: a head's `release_ref`, a release's `ref`. */
  private val tagOfMe: String =
    "COALESCE(me.release_ref, CASE WHEN me.kind = 'release' THEN me.ref END)"

  /** Another head that carried the tag stops carrying it. */
  val unmarkOthers: Command[SnapshotId] =
    sql"""UPDATE snapshot s
             SET release_ref = NULL
            FROM snapshot me
           WHERE me.id = ${Codecs.snapshotId}
             AND s.repo_id = me.repo_id
             AND s.id <> me.id
             AND s.release_ref = #$tagOfMe""".command

  /** Another plain release of the tag is superseded. */
  val supersedeOthers: Command[SnapshotId] =
    sql"""UPDATE snapshot s
             SET status = 'superseded'
            FROM snapshot me
           WHERE me.id = ${Codecs.snapshotId}
             AND s.repo_id = me.repo_id
             AND s.id <> me.id
             AND s.kind = 'release'
             AND s.status = 'ready'
             AND s.ref = #$tagOfMe""".command
}
