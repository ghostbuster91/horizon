package horizon.lsp

import java.nio.charset.StandardCharsets.UTF_8

import scala.jdk.CollectionConverters.*

import org.eclipse.jgit.diff.{HistogramDiff, RawText, RawTextComparator}

/** Translates a line of an editor buffer to the same line in the indexed snapshot of that
  * file (ADR 0010), from a line diff of the two texts. A line inside a changed hunk has no
  * counterpart, so a request there gets no answer rather than one about a different token.
  * One way only: every answer Horizon gives for a workspace file lies in another repository,
  * so nothing ever needs mapping back onto the buffer.
  *
  * Characters are not translated: a line outside every hunk is byte-for-byte the line in
  * the snapshot, so a column in one is the same column in the other.
  */
final class LineMap private (hunks: List[LineMap.Hunk]) {

  def toSnapshot(bufferLine: Int): Option[Int] = LineMap.translate(hunks, bufferLine, 0)
}

object LineMap {

  /** `[beginSnapshot, endSnapshot)` in the snapshot replaced by `[beginBuffer, endBuffer)`. */
  private final case class Hunk(
      beginSnapshot: Int,
      endSnapshot: Int,
      beginBuffer: Int,
      endBuffer: Int
  )

  val identity: LineMap = new LineMap(Nil)

  /** The diff is computed here, once per (snapshot text, buffer text) pair; JGit's diff is
    * a pure function of its two inputs, which is why this is not wrapped in an effect.
    */
  def between(snapshotText: String, bufferText: String): LineMap =
    if snapshotText == bufferText then identity
    else {
      val snapshot = RawText(snapshotText.getBytes(UTF_8))
      val buffer   = RawText(bufferText.getBytes(UTF_8))
      val edits    = HistogramDiff().diff(RawTextComparator.DEFAULT, snapshot, buffer).asScala.toList
      new LineMap(edits.map(e => Hunk(e.getBeginA, e.getEndA, e.getBeginB, e.getEndB)))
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
