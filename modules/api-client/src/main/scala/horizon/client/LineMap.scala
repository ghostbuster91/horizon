package horizon.client

import java.nio.charset.StandardCharsets.UTF_8

import scala.jdk.CollectionConverters.*

import org.eclipse.jgit.diff.{HistogramDiff, RawText, RawTextComparator}

/** Translates a line of a file in the user's checkout (an editor buffer, or the file on
  * disk) to the same line in the indexed snapshot of that file and back (ADR 0010, 0011),
  * from a line diff of the two texts. A line inside a changed hunk has no counterpart, so a
  * request there gets no answer rather than one about a different token. The editor only
  * ever maps towards the snapshot, since every answer it shows for a workspace file lies in
  * another repository; an agent's `symbols_at` also maps the answer back onto its file.
  *
  * Characters are not translated: a line outside every hunk is byte-for-byte the line in
  * the snapshot, so a column in one is the same column in the other.
  */
final class LineMap private (
    hunks: List[LineMap.Hunk],
    snapshotLines: Option[Int],
    bufferLines: Option[Int]
) {

  private val reversedHunks: List[LineMap.Hunk] = hunks.map(_.reversed)

  def toSnapshot(bufferLine: Int): Option[Int] =
    if bufferLine < 0 || bufferLines.exists(bufferLine >= _) then None
    else LineMap.translate(hunks, bufferLine, 0)

  def toBuffer(snapshotLine: Int): Option[Int] =
    if snapshotLine < 0 || snapshotLines.exists(snapshotLine >= _) then None
    else LineMap.translate(reversedHunks, snapshotLine, 0)

  /** True when the two texts are the same: every line is its own counterpart. */
  def isIdentity: Boolean = hunks.isEmpty
}

object LineMap {

  /** `[beginSnapshot, endSnapshot)` in the snapshot replaced by `[beginBuffer, endBuffer)`. */
  private final case class Hunk(
      beginSnapshot: Int,
      endSnapshot: Int,
      beginBuffer: Int,
      endBuffer: Int
  ) {
    def reversed: Hunk = Hunk(beginBuffer, endBuffer, beginSnapshot, endSnapshot)
  }

  val identity: LineMap = new LineMap(Nil, None, None)

  /** The diff is computed here, once per (snapshot text, buffer text) pair; JGit's diff is
    * a pure function of its two inputs, which is why this is not wrapped in an effect.
    * Line endings are normalized to LF (with a trailing LF on non-empty texts) so CRLF
    * checkouts or trailing-newline edits do not mark unchanged lines as edited.
    */
  def between(snapshotText: String, bufferText: String): LineMap = {
    val normSnap = normalizeNewlines(snapshotText)
    val normBuf  = normalizeNewlines(bufferText)
    if normSnap == normBuf then identity
    else {
      val snapshot = RawText(normSnap.getBytes(UTF_8))
      val buffer   = RawText(normBuf.getBytes(UTF_8))
      val edits    = HistogramDiff().diff(RawTextComparator.DEFAULT, snapshot, buffer).asScala.toList
      new LineMap(
        edits.map(e => Hunk(e.getBeginA, e.getEndA, e.getBeginB, e.getEndB)),
        snapshotLines = Some(snapshot.size),
        bufferLines = Some(buffer.size)
      )
    }
  }

  private def normalizeNewlines(text: String): String = {
    val lf = if text.contains('\r') then text.replace("\r\n", "\n") else text
    if lf.nonEmpty && !lf.endsWith("\n") then lf + "\n" else lf
  }

  @annotation.tailrec
  private def translate(hunks: List[Hunk], line: Int, offset: Int): Option[Int] =
    hunks match {
      case Nil                                  => Some(line + offset)
      case hunk :: _ if line < hunk.beginBuffer => Some(line + offset)
      case hunk :: _ if line < hunk.endBuffer   => None
      case hunk :: rest                         =>
        val shift = (hunk.endSnapshot - hunk.beginSnapshot) - (hunk.endBuffer - hunk.beginBuffer)
        translate(rest, line, offset + shift)
    }
}
