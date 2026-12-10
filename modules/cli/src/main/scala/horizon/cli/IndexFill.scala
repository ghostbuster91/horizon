package horizon.cli

import java.io.OutputStream

import cats.data.NonEmptyList
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.scip.PackageCoordinates
import horizon.scip.index.{
  FillSummary,
  ScipIndexMerge,
  ScipIndexReader,
  ScipMetadata,
  ScipTextFill,
  SourceTexts
}

/** The index `horizon upload` actually sends: the job's indexes as one (ADR 0049), with
  * `Document.text` filled in from the checkout (ADR 0014).
  *
  * Written to a temporary file rather than streamed straight into the PUT because the
  * upload declares its size up front (`createIndexUpload`'s `sizeBytes`, checked again at
  * finalize, spec §6), and the size is only known once every document has been written.
  */
object IndexFill {

  /** What [[merged]] wrote: the one index to upload, what the fill did, and the tool of
    * each index given, as `(name, version)`, in the order given and each once.
    * `localPackages` is every package written as a local one, as the `(name, version)`
    * its index gave it (ADR 0053): empty unless the upload said that all of them are local.
    */
  final case class MergedIndex(
      path: Path,
      summary: FillSummary,
      tools: Vector[(String, String)],
      localPackages: Vector[(String, String)] = Vector.empty
  )

  /** `indexes` as one index over `checkout`, deleted when the resource is released.
    *
    * All of them or nothing (ADR 0049 decision 5): an index that is missing, unreadable,
    * or that cannot be placed or merged fails this, before anything is uploaded.
    *
    * `allPackagesLocal` is `--all-packages-local` (ADR 0053): the packages the indexes
    * define are written as local packages.
    */
  def merged(
      indexes: NonEmptyList[IndexArgument],
      checkout: CheckoutSources,
      allPackagesLocal: Boolean = false
  ): Resource[IO, MergedIndex] =
    for {
      _      <- Resource.eval(indexes.traverse_(index => requireIndex(index.path)))
      out    <- Files[IO].tempFile(None, "horizon-index-", ".scip", None)
      result <- Resource.eval(writing(out) { os =>
                  ScipIndexMerge.merge(
                    indexes.map { index =>
                      ScipIndexMerge.Input(
                        name = index.path.toString,
                        open = fs2.io.toInputStreamResource(Files[IO].readAll(index.path)),
                        place = checkout.place(index, alone = indexes.tail.isEmpty)
                      )
                    },
                    os,
                    checkout.projectRoot,
                    checkout.files,
                    allPackagesLocal
                  )
                })
    } yield MergedIndex(
      out,
      result.summary,
      result.tools.map(tool => (tool.name, tool.version)),
      result.localPackages
    )

  /** The filled copy of the one index of a plain directory (`horizon indexer`, ADR 0037),
    * deleted when the resource is released. The index stays as it is rooted, and
    * `sources` alone says what its files are.
    */
  def filled(
      index: Path,
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): Resource[IO, (Path, FillSummary)] =
    for {
      _       <- Resource.eval(requireIndex(index))
      out     <- Files[IO].tempFile(None, "horizon-index-", ".scip", None)
      summary <- Resource.eval(
                   fs2.io
                     .toInputStreamResource(Files[IO].readAll(index))
                     .use(in => writing(out)(os => ScipTextFill.fill(in, os)(sources)))
                 )
    } yield (out, summary)

  /** The tool of each index, read off its leading metadata alone, as [[MergedIndex.tools]]
    * has them. For indexes that are uploaded without being rewritten (`--no-fill-text`).
    */
  def tools(indexes: NonEmptyList[IndexArgument]): IO[Vector[(String, String)]] =
    indexes.toList.toVector
      .traverse { index =>
        requireIndex(index.path) *>
          fs2.io
            .toInputStreamResource(Files[IO].readAll(index.path))
            .use(ScipIndexReader.open(_).map(_.metadata.tool))
            .adaptError { case failure: horizon.scip.index.ScipIndexException =>
              CliException(s"${index.path}: ${failure.getMessage}")
            }
            .map(tool => (tool.name, tool.version))
      }
      .map(_.distinct)

  /** What the CI log should say about a fill: one line of totals, then every path that
    * could not be filled, so that a misconfigured step names its own problem, then one line
    * for the tracked files the index did not name (ADR 0033). Those skipped are counted, not
    * listed: images and fonts are skipped as a matter of course, and would drown the rest.
    * Then, when git could be asked, one line for the indexed files it does not track (ADR
    * 0046). Last, when several indexes named one file, how many such files there were (ADR
    * 0049).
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
    val merged = Option.when(summary.merged > 0)(
      s"Files more than one index names, each written as one document: ${summary.merged}."
    )
    (totals :: (missing ++ refused).toList) ++ (unindexed :: untracked.toList) ++ merged.toList
  }

  /** What the CI log should say about `--all-packages-local` (ADR 0053): every package
    * that was made local, and the name it has now. They are listed, since a package that
    * should not be here (a dependency's, which a misattributed definition made the index
    * define) is navigation into that dependency silently lost, and two packages under one
    * local name are one package from here on.
    */
  def describeLocal(packages: Vector[(String, String)]): List[String] =
    if packages.isEmpty then
      List(
        "--all-packages-local: the indexes define no package, so nothing was made local."
      )
    else
      s"--all-packages-local: ${packages.size} package(s) uploaded as this repository's own " +
        "code, joined with no other repository's:" ::
        packages.toList.map((name, version) =>
          s"  local: $name $version, as ${PackageCoordinates.localName(name)}"
        )

  private def requireIndex(index: Path): IO[Unit] =
    Files[IO].isRegularFile(index).flatMap { exists =>
      IO.raiseUnless(exists)(
        CliException(s"Index file does not exist or is not a regular file: $index")
      )
    }

  /** fs2 end to end: `write`'s `OutputStream` is turned into a byte stream written to
    * `out`. What `write` answers is only known when it finishes, inside the writer, hence
    * the `Ref`.
    */
  private def writing[A](out: Path)(write: OutputStream => IO[A]): IO[A] =
    Ref.of[IO, Option[A]](None).flatMap { result =>
      fs2.io
        .readOutputStream[IO](ChunkSize)(os => write(os).flatMap(done => result.set(Some(done))))
        .through(Files[IO].writeAll(out))
        .compile
        .drain >> result.get.flatMap {
        case Some(done) => IO.pure(done)
        case None       => IO.raiseError(IllegalStateException("the fill ended without a summary"))
      }
    }

  private val ChunkSize: Int = 64 * 1024
}
