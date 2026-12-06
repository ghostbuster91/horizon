package horizon.cli

import cats.effect.std.Console
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import weaver.SimpleIOSuite

import horizon.api.CrossRepoFixture.{Mention, RepoFixture, SourceFile}
import horizon.api.GqlSnapshotKind

/** What the artifact indexer tells Horizon about each way a job can end, with Horizon,
  * the Maven repository and scip-java all stood in for.
  */
object ArtifactIndexerSuite extends SimpleIOSuite {

  private val job = ArtifactJob("claim-1", "com.acme", "lib", "1.0.0", attempt = 1)

  private enum Told {
    case Uploaded(commitSha: String, bytes: Long)
    case Failed(outcome: ArtifactJobOutcome, detail: String)
  }

  /** One job in the queue, and a record of what was said about it. */
  private def horizon(told: Ref[IO, List[Told]], queue: Ref[IO, List[ArtifactJob]]) =
    new ArtifactIndexerApi[IO] {
      def claim: IO[Option[ArtifactJob]]                                       = queue.modify(jobs => (jobs.drop(1), jobs.headOption))
      def upload(job: ArtifactJob, index: Path, commitSha: String): IO[String] =
        Files[IO].size(index).flatMap { bytes =>
          told.update(_ :+ Told.Uploaded(commitSha, bytes)).as("ingest-7")
        }
      def fail(job: ArtifactJob, outcome: ArtifactJobOutcome, detail: String): IO[Boolean] =
        told.update(_ :+ Told.Failed(outcome, detail)).as(true)
    }

  private def publishing(result: Path => Either[FetchFailure, FetchedArtifact]) =
    new ArtifactSource[IO] {
      def fetch(coordinates: MavenCoordinates): IO[Either[FetchFailure, FetchedArtifact]] =
        Files[IO].tempFile.use(_ => IO.unit) *> sourcesJar.map(result)
    }

  /** A file to stand for the sources jar: `abc`, whose SHA-1 is well known. */
  private val sourcesJar: IO[Path] =
    Files[IO].createTempFile.flatTap(file =>
      fs2.Stream.emit("abc").through(Files[IO].writeUtf8(file)).compile.drain
    )

  private def fetched(sources: Path): FetchedArtifact =
    FetchedArtifact(
      ResolvedJar(job.coordinates, Path("/nowhere/lib-1.0.0.jar")),
      Some(sources),
      Nil
    )

  private def building(result: Path => IO[Either[BuildFailure, BuiltIndex]]) =
    new ArtifactIndexBuilder[IO] {
      def build(artifact: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] =
        result(work)
    }

  /** A real index of one file, its text embedded, as the cross-repository fixture makes them. */
  private val index = RepoFixture(
    "lib",
    "0" * 40,
    "refs/tags/1.0.0",
    GqlSnapshotKind.RELEASE,
    List(
      SourceFile(
        "com/acme/Lib.java",
        "package com.acme;\n\npublic class Lib {}\n",
        List(
          Mention(
            2,
            "Lib",
            "scip-java maven maven/com.acme/lib 1.0.0 com/acme/Lib#",
            isDefinition = true
          )
        )
      )
    )
  ).indexBytes

  private def emptyIndex(work: Path): IO[Either[BuildFailure, BuiltIndex]] = {
    val root = work / "src"
    Files[IO].createDirectories(root) *>
      fs2.Stream
        .chunk(fs2.Chunk.byteVector(index))
        .through(Files[IO].writeAll(work / "index.scip"))
        .compile
        .drain
        .as(Right(BuiltIndex(work / "index.scip", root)))
  }

  private def run(
      source: ArtifactSource[IO],
      builder: ArtifactIndexBuilder[IO]
  ): IO[(Int, List[Told])] =
    for {
      told  <- Ref.of[IO, List[Told]](Nil)
      queue <- Ref.of[IO, List[ArtifactJob]](List(job))
      taken <- ArtifactIndexer.instance(horizon(told, queue), source, builder, Quiet).drain
      said  <- told.get
    } yield (taken, said)

  test("an index is uploaded under the SHA-1 of the sources jar") {
    run(publishing(sources => Right(fetched(sources))), building(emptyIndex)).map { (taken, said) =>
      expect.same(1, taken) and
        // sha1("abc")
        expect.same(
          List(Told.Uploaded("a9993e364706816aba3e25717850c26c9cd0d89d", index.size)),
          said
        )
    }
  }

  test(
    "a library no repository publishes is unsupported, and one that could not be reached is retried"
  ) {
    for {
      absent <-
        run(publishing(_ => Left(FetchFailure.NotPublished("not public"))), building(emptyIndex))
      offline <-
        run(publishing(_ => Left(FetchFailure.Unreachable("timed out"))), building(emptyIndex))
    } yield expect.all(
      absent._2 == List(Told.Failed(ArtifactJobOutcome.UNSUPPORTED, "not public")),
      offline._2 == List(Told.Failed(ArtifactJobOutcome.RETRY, "timed out"))
    )
  }

  test("what scip-java could not index is a failure, with what it said") {
    for {
      scala2 <- run(
                  publishing(sources => Right(fetched(sources))),
                  building(_ => IO.pure(Left(BuildFailure.Unsupported("a Scala 2 library"))))
                )
      broken <- run(
                  publishing(sources => Right(fetched(sources))),
                  building(_ => IO.pure(Left(BuildFailure.Failed("javac exited with code 1"))))
                )
    } yield expect.all(
      scala2._2 == List(Told.Failed(ArtifactJobOutcome.UNSUPPORTED, "a Scala 2 library")),
      broken._2 == List(Told.Failed(ArtifactJobOutcome.FAILED, "javac exited with code 1"))
    )
  }

  test("anything else that goes wrong is worth another try, and the indexer goes on") {
    run(
      publishing(sources => Right(fetched(sources))),
      building(_ => IO.raiseError(java.io.IOException("No space left on device")))
    ).map { (taken, said) =>
      expect.all(
        taken == 1,
        said.collect { case Told.Failed(outcome, detail) =>
          (outcome, detail.contains("No space left"))
        } ==
          List((ArtifactJobOutcome.RETRY, true))
      )
    }
  }

  private object Quiet extends Console[IO] {
    def readLineWithCharset(charset: java.nio.charset.Charset): IO[String] = IO.pure("")
    def print[A](a: A)(using cats.Show[A]): IO[Unit]                       = IO.unit
    def println[A](a: A)(using cats.Show[A]): IO[Unit]                     = IO.unit
    def error[A](a: A)(using cats.Show[A]): IO[Unit]                       = IO.unit
    def errorln[A](a: A)(using cats.Show[A]): IO[Unit]                     = IO.unit
  }
}
