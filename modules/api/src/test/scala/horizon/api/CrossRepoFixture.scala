package horizon.api

import java.util.regex.Pattern

import scala.util.chaining.*

import cats.effect.{IO, Resource}
import io.circe.Decoder
import org.scip_code.scip as wire
import scodec.bits.ByteVector

import horizon.git.{GitBlob, GitMirrors, GitSnapshot, MirrorRepo}

/** Four repositories for spec §8's cross-repo verification, written as Java source and
  * indexed the way scip-java would index them — one library release, one consumer of it,
  * and two leaf services with no `maven-publish`:
  *
  *   - `acme/mylib` at `refs/tags/v1.2.3`, uploaded as a `RELEASE`: publishes
  *     `maven/com.acme/mylib 1.2.3`, so its definitions carry real coordinates.
  *   - `acme/consumer`, a branch head compiled against exactly `mylib 1.2.3` — the §2
  *     step-3 exact join.
  *   - `acme/billing`, a leaf compiled against `mylib 1.1.0`, a version that was never
  *     indexed — the §2 step-4 approximate fallback.
  *   - `acme/shipping`, a leaf that shares billing's `com.acme.Util` / `com.acme.Main`
  *     class names *and* file paths, so both emit byte-identical `. .` sentinel symbol
  *     strings (notes §8) — the §7 requirement-1 isolation case.
  *
  * Occurrence positions are not typed in by hand: each [[Mention]] names a token on a
  * line, and its range is wherever that whole word sits in the source text, so the ranges
  * the assertions expect and the text the git double serves cannot disagree.
  */
object CrossRepoFixture {

  val Org: String = "acme"

  val LibGreeter: String = "scip-java maven maven/com.acme/mylib 1.2.3 com/acme/mylib/Greeter#"
  val LibGreet: String   =
    "scip-java maven maven/com.acme/mylib 1.2.3 com/acme/mylib/Greeter#greet()."

  /** The same API, at a version no snapshot provides. */
  val OldGreeter: String = "scip-java maven maven/com.acme/mylib 1.1.0 com/acme/mylib/Greeter#"
  val OldGreet: String   =
    "scip-java maven maven/com.acme/mylib 1.1.0 com/acme/mylib/Greeter#greet()."

  val ConsumerApp: String    = "scip-java maven . . com/acme/consumer/App#"
  val SentinelMain: String   = "scip-java maven . . com/acme/Main#"
  val SentinelUtil: String   = "scip-java maven . . com/acme/Util#"
  val SentinelFormat: String = "scip-java maven . . com/acme/Util#format()."

  // ---- read-model shapes the suite decodes GraphQL responses into ----

  final case class Span(startLine: Int, startCharacter: Int, endLine: Int, endCharacter: Int)
      derives Decoder

  final case class Loc(
      repoOwner: String,
      repoName: String,
      path: String,
      range: Span,
      commitSha: String,
      ref: Option[String]
  ) derives Decoder

  // ---- the fixture model ----

  /** One occurrence: the `nth` whole-word match of `token` on `line`. */
  final case class Mention(
      line: Int,
      token: String,
      symbol: String,
      isDefinition: Boolean,
      nth: Int = 0
  )

  final case class SourceFile(path: String, text: String, mentions: List[Mention]) {

    private val lines: Vector[String] = text.split("\n", -1).toVector

    /** `None` when the token is not on that line — surfaced by the suite's fixture check
      * rather than thrown, and encoded as an impossible range so that ingest would reject
      * it too.
      */
    def column(mention: Mention): Option[Int] =
      lines
        .lift(mention.line)
        .flatMap { line =>
          s"\\b${Pattern.quote(mention.token)}\\b".r
            .findAllMatchIn(line)
            .map(_.start)
            .drop(mention.nth)
            .nextOption()
        }

    /** The source text under a mention's range — what the fixture check compares. */
    def textAt(mention: Mention): Option[String] =
      for {
        line  <- lines.lift(mention.line)
        start <- column(mention)
      } yield line.substring(start, start + mention.token.length)

    def span(mention: Mention): Span = {
      val start = column(mention).getOrElse(-1)
      Span(mention.line, start, mention.line, start + mention.token.length)
    }

    def lineCount: Int = lines.size

    /** Each definition also gets the `SymbolInformation` scip-java emits for it, named
      * after its token — what symbol search and hover's `displayName` read.
      */
    private[CrossRepoFixture] def toWire: wire.Document =
      mentions
        .filter(_.isDefinition)
        .foldLeft(wire.Document.newBuilder.setRelativePath(path).setLanguage("java")) {
          (builder, mention) =>
            builder.addSymbols(
              wire.SymbolInformation.newBuilder
                .setSymbol(mention.symbol)
                .setDisplayName(mention.token)
            )
        }
        .pipe(withSymbols =>
          mentions.foldLeft(withSymbols) { (builder, mention) =>
            val range = span(mention)
            builder.addOccurrences(
              wire.Occurrence.newBuilder
                .setSymbol(mention.symbol)
                .setSymbolRoles(if mention.isDefinition then 1 else 0)
                .setSingleLineRange(
                  wire.SingleLineRange.newBuilder
                    .setLine(range.startLine)
                    .setStartCharacter(range.startCharacter)
                    .setEndCharacter(range.endCharacter)
                )
            )
          }
        )
        .build
  }

  final case class RepoFixture(
      name: String,
      commitSha: String,
      ref: String,
      kind: GqlSnapshotKind,
      files: List[SourceFile]
  ) {
    def cloneUrl: String = s"https://ghe.example.com/$Org/$name.git"

    def location(file: SourceFile, mention: Mention): Loc =
      Loc(Org, name, file.path, file.span(mention), commitSha, Some(ref))

    /** An aggregated `index.scip` exactly as notes §1 describes it: a metadata-only
      * `Index`, then one `Index` per document, concatenated — the shape the streaming
      * reader the worker uses expects, so these bytes go through the same parse path a
      * real CI upload does.
      */
    def indexBytes: ByteVector = {
      val metadata = wire.Index.newBuilder
        .setMetadata(
          wire.Metadata.newBuilder
            .setProjectRoot(s"file:///build/$name/")
            .setToolInfo(wire.ToolInfo.newBuilder.setName("scip-java").setVersion("0.10.0"))
        )
        .build
      val documents = files.map(file => wire.Index.newBuilder.addDocuments(file.toWire).build)
      (metadata :: documents).foldLeft(ByteVector.empty)((bytes, index) =>
        bytes ++ ByteVector.view(index.toByteArray)
      )
    }
  }

  // ---- acme/mylib @ v1.2.3 (release) ----

  val greeterClass: Mention = Mention(2, "Greeter", LibGreeter, isDefinition = true)
  val greetMethod: Mention  = Mention(3, "greet", LibGreet, isDefinition = true)

  val greeterJava: SourceFile = SourceFile(
    "src/main/java/com/acme/mylib/Greeter.java",
    """package com.acme.mylib;
      |
      |public class Greeter {
      |  public String greet(String name) {
      |    return "Hello, " + name;
      |  }
      |}
      |""".stripMargin,
    List(greeterClass, greetMethod)
  )

  val mylib: RepoFixture =
    RepoFixture("mylib", "1" * 40, "refs/tags/v1.2.3", GqlSnapshotKind.RELEASE, List(greeterJava))

  // ---- acme/consumer (branch head, depends on mylib 1.2.3) ----

  val consumerImport: Mention = Mention(2, "Greeter", LibGreeter, isDefinition = false)
  val consumerGreet1: Mention = Mention(7, "greet", LibGreet, isDefinition = false)
  val consumerGreet2: Mention = Mention(8, "greet", LibGreet, isDefinition = false)

  val appJava: SourceFile = SourceFile(
    "src/main/java/com/acme/consumer/App.java",
    """package com.acme.consumer;
      |
      |import com.acme.mylib.Greeter;
      |
      |public class App {
      |  public static void main(String[] args) {
      |    Greeter greeter = new Greeter();
      |    System.out.println(greeter.greet("world"));
      |    System.out.println(greeter.greet("again"));
      |  }
      |}
      |""".stripMargin,
    List(
      consumerImport,
      Mention(4, "App", ConsumerApp, isDefinition = true),
      Mention(6, "Greeter", LibGreeter, isDefinition = false),
      consumerGreet1,
      consumerGreet2
    )
  )

  val consumer: RepoFixture =
    RepoFixture("consumer", "2" * 40, "refs/heads/main", GqlSnapshotKind.BRANCH_HEAD, List(appJava))

  // ---- the two leaves: identical class names, identical paths ----

  val UtilPath: String = "src/main/java/com/acme/Util.java"
  val MainPath: String = "src/main/java/com/acme/Main.java"

  val billingUtilFormat: Mention = Mention(3, "format", SentinelFormat, isDefinition = true)
  val billingOldGreet: Mention   = Mention(6, "greet", OldGreet, isDefinition = false)
  val billingFormatCall: Mention = Mention(7, "format", SentinelFormat, isDefinition = false)

  val billingUtil: SourceFile = SourceFile(
    UtilPath,
    """package com.acme;
      |
      |public class Util {
      |  public static String format(String s) {
      |    return s.trim();
      |  }
      |}
      |""".stripMargin,
    List(Mention(2, "Util", SentinelUtil, isDefinition = true), billingUtilFormat)
  )

  val billingMain: SourceFile = SourceFile(
    MainPath,
    """package com.acme;
      |
      |import com.acme.mylib.Greeter;
      |
      |public class Main {
      |  public static void main(String[] args) {
      |    String text = new Greeter().greet("billing");
      |    System.out.println(Util.format(text));
      |  }
      |}
      |""".stripMargin,
    List(
      Mention(2, "Greeter", OldGreeter, isDefinition = false),
      Mention(4, "Main", SentinelMain, isDefinition = true),
      billingOldGreet,
      Mention(7, "Util", SentinelUtil, isDefinition = false),
      billingFormatCall
    )
  )

  val billing: RepoFixture = RepoFixture(
    "billing",
    "3" * 40,
    "refs/heads/main",
    GqlSnapshotKind.BRANCH_HEAD,
    List(billingUtil, billingMain)
  )

  val shippingUtilFormat: Mention  = Mention(4, "format", SentinelFormat, isDefinition = true)
  val shippingFormatCall1: Mention = Mention(4, "format", SentinelFormat, isDefinition = false)
  val shippingFormatCall2: Mention = Mention(5, "format", SentinelFormat, isDefinition = false)

  /** A different body at a different line from billing's — so a definition that crossed
    * over would land somewhere observably wrong, not on an identical range.
    */
  val shippingUtil: SourceFile = SourceFile(
    UtilPath,
    """package com.acme;
      |
      |/** Shipping's own helper: same name as billing's, unrelated code. */
      |public class Util {
      |  public static String format(String s) {
      |    return s.toUpperCase();
      |  }
      |}
      |""".stripMargin,
    List(Mention(3, "Util", SentinelUtil, isDefinition = true), shippingUtilFormat)
  )

  val shippingMain: SourceFile = SourceFile(
    MainPath,
    """package com.acme;
      |
      |public class Main {
      |  public static void main(String[] args) {
      |    System.out.println(Util.format("parcel"));
      |    System.out.println(Util.format("crate"));
      |  }
      |}
      |""".stripMargin,
    List(
      Mention(2, "Main", SentinelMain, isDefinition = true),
      Mention(4, "Util", SentinelUtil, isDefinition = false),
      shippingFormatCall1,
      Mention(5, "Util", SentinelUtil, isDefinition = false),
      shippingFormatCall2
    )
  )

  val shipping: RepoFixture = RepoFixture(
    "shipping",
    "4" * 40,
    "refs/heads/main",
    GqlSnapshotKind.BRANCH_HEAD,
    List(shippingUtil, shippingMain)
  )

  /** Upload order: library first, so that the job queue's oldest-first claim also ingests
    * it first — although nothing here depends on that, since every read filters on
    * `ready` and resolution happens at query time, not ingest time.
    */
  val repos: List[RepoFixture] = List(mylib, consumer, billing, shipping)

  /** Serves exactly the files above, at exactly the commits above, and fails loudly for
    * anything else — so a worker that asked for the wrong repo or commit would fail its
    * job instead of ingesting against an empty tree.
    */
  val git: GitMirrors[IO] = new GitMirrors[IO] {
    override def open(repo: MirrorRepo, commitSha: String): Resource[IO, GitSnapshot[IO]] =
      repos.find(r => repo.org == Org && repo.name == r.name && r.commitSha == commitSha) match {
        case None =>
          Resource.eval(
            IO.raiseError(
              new IllegalStateException(s"no fixture for ${repo.slug} at $commitSha")
            )
          )
        case Some(fixture) =>
          val byPath = fixture.files.map(file => file.path -> file).toMap
          Resource.pure(new GitSnapshot[IO] {
            override def blob(path: String): IO[Option[GitBlob]] =
              IO.pure(byPath.get(path).map { file =>
                GitBlob(f"${file.text.hashCode.toLong & 0xffffffffL}%040x", file.lineCount)
              })
            override def contents(path: String): IO[Option[ByteVector]] =
              IO.pure(byPath.get(path).map(file => ByteVector.view(file.text.getBytes("UTF-8"))))
          })
      }
  }
}
