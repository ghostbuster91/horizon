package horizon.scip

import scala.io.Source
import scala.util.Using

/** Runs the parser over every symbol string scip-java actually emits, taken from its
  * checked-in snapshot goldens (notes §16 calls them "the best human-readable spec of
  * the data model").
  *
  * The properties here are the ones that have to hold for *all* of them, which is a
  * stronger statement than any hand-written case: whatever the indexer writes, Horizon
  * reads it, and reads it losslessly.
  */
class GoldenSymbolsTest extends munit.FunSuite:

  private val goldens: List[String] =
    Using.resource(Source.fromResource("golden-symbols.txt")): source =>
      source.getLines().filterNot(_.startsWith("#")).filter(_.nonEmpty).toList

  test("the corpus is actually loaded"):
    // Guards against a silent empty-resource regression turning every property below
    // into a vacuous pass.
    assert(goldens.sizeIs > 600, s"only ${goldens.size} golden symbols loaded")

  test("every golden symbol parses"):
    val failures = goldens.flatMap(text => ScipSymbol.parse(text).left.toOption.map(text -> _))
    assertEquals(failures.map((t, e) => s"$t -> ${e.message}"), Nil)

  test("parsing round-trips byte-for-byte"):
    // The indexer quotes exactly when it must, so canonical re-encoding must reproduce
    // the input. Were that to drift, symbol_hash would still be computed from `text` —
    // but a mismatch here means the parser has misread a field boundary.
    val drifted = globals.filter(g => g.render != g.text).map(g => s"${g.text} -> ${g.render}")
    assertEquals(drifted, Nil)

  test("descriptor parsing is lossless"):
    val drifted = globals.flatMap: g =>
      g.descriptorList match
        case Left(err)          => Some(s"${g.text} -> ${err.message}")
        case Right(descriptors) =>
          val reencoded = descriptors.map(_.encode).mkString
          Option.when(reencoded != g.descriptors)(s"${g.descriptors} -> $reencoded")
    assertEquals(drifted, Nil)

  test("every golden symbol yields a display name"):
    // Spec §1: an unresolved symbol can display nothing but its parsed descriptors, so
    // this is the whole fallback and it has to work on real data.
    assertEquals(globals.filter(_.fallbackDisplayName.isEmpty).map(_.text), Nil)

  test("locals are recognised and kept out of the global vocabulary"):
    val locals = goldens.filter(_.startsWith("local "))
    assert(locals.nonEmpty)
    locals.foreach: text =>
      ScipSymbol.parse(text) match
        case Right(ScipSymbol.Local(_, id)) => assert(id >= 0)
        case other                          => fail(s"$text parsed as $other")

  test("the corpus covers the package shapes the design branches on"):
    // notes §8 and §9. If a scip-java upgrade stops producing one of these, the
    // corresponding branch in PackageCoordinates has lost its only real-data coverage.
    val shapes = globals.map(_.coordinates).map:
      case PackageCoordinates.Unknown  => "sentinel"
      case PackageCoordinates.Jdk(_)   => "jdk"
      case PackageCoordinates.Maven(_, _, _) => "maven"
      case PackageCoordinates.Other(_, _)    => "other"
    assertEquals(shapes.toSet, Set("sentinel", "jdk"))

  test("sentinel symbols are a large share of the corpus, not an edge case"):
    // Spec §7: the goldens are built without maven-publish, so unattributed symbols
    // dominate — which is what makes repo-scoped hashing a hot path, not a corner.
    assert(globals.count(_.isSentinelPackage) * 2 > globals.size)

  private lazy val globals: List[ScipSymbol.Global] =
    goldens.flatMap(ScipSymbol.parse(_).toOption).collect { case g: ScipSymbol.Global => g }
