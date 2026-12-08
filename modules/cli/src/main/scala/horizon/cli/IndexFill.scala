package horizon.cli

import cats.effect.{IO, Ref, Resource}
import fs2.io.file.{Files, Path}

import horizon.scip.index.{FillSummary, ScipMetadata, ScipTextFill, SourceTexts}

/** The index `horizon upload` actually sends: the indexer's, with `Document.text` filled
  * in from the checkout (ADR 0014).
  *
  * Written to a temporary file rather than streamed straight into the PUT because the
  * upload declares its size up front (`createIndexUpload`'s `sizeBytes`, checked again at
  * finalize, spec §6), and the size is only known once every document has been filled.
  */
object IndexFill {

  /** The filled copy of `index`, deleted when the resource is released. */
  def filled(
      index: Path,
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): Resource[IO, (Path, FillSummary)] =
    for {
      _       <- Resource.eval(requireIndex(index))
      out     <- Files[IO].tempFile(None, "horizon-index-", ".scip", None)
      summary <- Resource.eval(fill(index, out, sources))
    } yield (out, summary)

  /** What the CI log should say about a fill: one line of totals, then every path that
    * could not be filled, so that a misconfigured step names its own problem, then one line
    * for the tracked files the index did not name (ADR 0033). Those skipped are counted, not
    * listed: images and fonts are skipped as a matter of course, and would drown the rest.
    * Last, when git could be asked, one line for the indexed files it does not track (ADR
    * 0046).
    */
  def describe(summary: FillSummary): List[String] = {
    val totals =
      s"Source text: ${summary.filled} filled from the checkout, ${summary.alreadyPresent} " +
        s"embedded by the indexer, ${summary.missing.size} missing, ${summary.refused.size} " +
        s"refused (of ${summary.documents} documents)."
    val missing   = summary.missing.map(path => s"  missing: $path")
    val refused   = summary.refused.map((path, reason) => s"  refused: $path ($reason)")
    val unindexed =
      s"Tracked files the index does not name: ${summary.unindexed} added, " +
        s"${summary.skipped.size} skipped (binary, empty or over the size limit)."
    // Counted, not listed: a build with code generation writes hundreds of them.
    val untracked = summary.untracked.map(paths =>
      s"Indexed files git does not track at the commit (generated sources, mostly): " +
        s"${paths.size}. They open in Horizon, not on the code host."
    )
    (totals :: (missing ++ refused).toList) ++ (unindexed :: untracked.toList)
  }

  private def requireIndex(index: Path): IO[Unit] =
    Files[IO].isRegularFile(index).flatMap { exists =>
      IO.raiseUnless(exists)(
        CliException(s"Index file does not exist or is not a regular file: $index")
      )
    }

  /** fs2 end to end: the index is read as a byte stream handed to the fill as an
    * `InputStream`, and the fill's `OutputStream` is turned back into a byte stream
    * written to `out`. The summary is only known when the fill finishes, inside the
    * writer, hence the `Ref`.
    */
  private def fill(
      index: Path,
      out: Path,
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): IO[FillSummary] =
    Ref.of[IO, Option[FillSummary]](None).flatMap { result =>
      fs2.io
        .toInputStreamResource(Files[IO].readAll(index))
        .use { in =>
          fs2.io
            .readOutputStream[IO](ChunkSize) { os =>
              ScipTextFill.fill(in, os)(sources).flatMap(summary => result.set(Some(summary)))
            }
            .through(Files[IO].writeAll(out))
            .compile
            .drain
        } >> result.get.flatMap {
        case Some(summary) => IO.pure(summary)
        case None          => IO.raiseError(IllegalStateException("the fill ended without a summary"))
      }
    }

  private val ChunkSize: Int = 64 * 1024
}
