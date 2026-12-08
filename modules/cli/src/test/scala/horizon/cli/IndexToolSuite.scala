package horizon.cli

import cats.effect.IO
import fs2.io.file.{Files, Path}
import org.scip_code.scip as wire
import weaver.SimpleIOSuite

/** `horizon upload` declares the tool its index names, so that the upload and the snapshot
  * it makes are named alike.
  */
object IndexToolSuite extends SimpleIOSuite {

  private def withIndex[A](tool: String)(use: Path => IO[A]): IO[A] =
    Files[IO].tempFile.use { path =>
      val index = wire.Index.newBuilder
        .setMetadata(
          wire.Metadata.newBuilder
            .setProjectRoot("file:///build/repo")
            .setToolInfo(wire.ToolInfo.newBuilder.setName(tool).setVersion("0.2.10"))
        )
        .build
      fs2.Stream
        .emits(index.toByteArray.toSeq)
        .through(Files[IO].writeAll(path))
        .compile
        .drain >> use(path)
    }

  test("without --tool, the upload declares the tool the index names") {
    withIndex("scip-go")(IndexTool.declared(_, None)).map(tool => expect.same("scip-go", tool))
  }

  test("a --tool that agrees with the index is taken") {
    withIndex("scip-go")(IndexTool.declared(_, Some("scip-go")))
      .map(tool => expect.same("scip-go", tool))
  }

  test("a --tool that disagrees with the index is refused before anything is sent") {
    withIndex("scip-go")(IndexTool.declared(_, Some("scip-java"))).attempt.map {
      case Left(CliException(message)) =>
        expect(message.contains("scip-java")) and expect(message.contains("scip-go"))
      case other => failure(s"expected a CliException, got $other")
    }
  }
}
