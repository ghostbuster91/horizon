package horizon.scip

import scala.io.Source
import scala.util.Using

import weaver.SimpleIOSuite

/** Runs the parser over every symbol string scip-java actually emits, taken from its
  * checked-in snapshot goldens (notes §16 calls them "the best human-readable spec of
  * the data model").
  *
  * The properties here are the ones that have to hold for *all* of them, which is a
  * stronger statement than any hand-written case: whatever the indexer writes, Horizon
  * reads it, and reads it losslessly.
  */
object GoldenSymbolsSuite extends SimpleIOSuite {

  private val goldens: List[String] =
    Using.resource(Source.fromResource("golden-symbols.txt")) { source =>
      source.getLines().filterNot(_.startsWith("#")).filter(_.nonEmpty).toList
    }

  private lazy val globals: List[ScipSymbol.Global] =
    goldens.flatMap(ScipSymbol.parse(_).toOption).collect { case g: ScipSymbol.Global => g }

  pureTest("the corpus is actually loaded") {
    // Guards against a silent empty-resource regression turning every property below
    // into a vacuous pass.
    expect(goldens.sizeIs > 600)
  }

  pureTest("every golden symbol parses") {
    val failures = goldens.flatMap(text => ScipSymbol.parse(text).left.toOption.map(text -> _))
    expect.same(Nil, failures.map((text, error) => s"$text -> ${error.message}"))
  }

  pureTest("parsing round-trips byte-for-byte") {
    // The indexer quotes exactly when it must, so canonical re-encoding must reproduce
    // the input. Were that to drift, symbol_hash would still be computed from `text` —
    // but a mismatch here means the parser has misread a field boundary.
    val drifted = globals
      .filter(global => global.render != global.text)
      .map { global =>
        s"${global.text} -> ${global.render}"
      }
    expect.same(Nil, drifted)
  }

  pureTest("descriptor parsing is lossless") {
    val drifted = globals.flatMap { global =>
      global.descriptorList match {
        case Left(error)        => Some(s"${global.text} -> ${error.message}")
        case Right(descriptors) =>
          val reencoded = descriptors.map(_.encode).mkString
          Option.when(reencoded != global.descriptors)(s"${global.descriptors} -> $reencoded")
      }
    }
    expect.same(Nil, drifted)
  }

  pureTest("every golden symbol yields a display name") {
    // Spec §1: an unresolved symbol can display nothing but its parsed descriptors, so
    // this is the whole fallback and it has to work on real data.
    expect.same(Nil, globals.filter(_.fallbackDisplayName.isEmpty).map(_.text))
  }

  pureTest("locals are recognised and kept out of the global vocabulary") {
    val locals = goldens.filter(_.startsWith("local "))
    expect(locals.nonEmpty).and(forEach(locals) { text =>
      ScipSymbol.parse(text) match {
        case Right(ScipSymbol.Local(_, id)) => expect(id >= 0)
        case other                          => failure(s"$text parsed as $other")
      }
    })
  }

  pureTest("the corpus covers the package shapes the design branches on") {
    // notes §8 and §9. If a scip-java upgrade stops producing one of these, the
    // corresponding branch in ResolvedDependencys has lost its only real-data coverage.
    val shapes = globals
      .map(_.coordinates)
      .map {
        case ResolvedDependencys.Unknown        => "sentinel"
        case ResolvedDependencys.Jdk(_)         => "jdk"
        case ResolvedDependencys.Maven(_, _, _) => "maven"
        case ResolvedDependencys.Other(_, _)    => "other"
      }
    expect.same(Set("sentinel", "jdk"), shapes.toSet)
  }

  pureTest("sentinel symbols are a large share of the corpus, not an edge case") {
    // Spec §7: the goldens are built without maven-publish, so unattributed symbols
    // dominate — which is what makes repo-scoped hashing a hot path, not a corner.
    expect(globals.count(_.isSentinelPackage) * 2 > globals.size)
  }
}
