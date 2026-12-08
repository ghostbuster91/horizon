package horizon.cli

import cats.effect.IO
import fs2.io.file.{Files, Path}

import horizon.scip.index.ScipIndexReader

/** The tool name an upload declares: the one its index's metadata names.
  *
  * The server names the snapshot by the index's metadata (`snapshot.tool_name`), and the
  * upload by what `createIndexUpload` declared before the index was sent. Declaring
  * anything else made the two disagree: `horizon indexed` never found the snapshot, and
  * `SnapshotGc` stopped seeing the upload's running job. So the name is read off the index
  * rather than defaulted, and a `--tool` that disagrees is refused.
  */
object IndexTool {

  /** Reads only the index's leading metadata message. */
  def declared(index: Path, option: Option[String]): IO[String] =
    fs2.io
      .toInputStreamResource(Files[IO].readAll(index))
      .use(ScipIndexReader.open(_).map(_.metadata.tool.name))
      .flatMap(named => check(named, option))

  private[cli] def check(named: String, option: Option[String]): IO[String] =
    option match {
      case Some(tool) if tool != named =>
        IO.raiseError(
          CliException(s"--tool is $tool, but the index was made by $named: leave --tool out")
        )
      case _ => IO.pure(named)
    }
}
