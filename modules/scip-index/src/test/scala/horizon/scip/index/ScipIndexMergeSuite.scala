package horizon.scip.index

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}

import scala.jdk.CollectionConverters.*

import cats.data.NonEmptyList
import cats.effect.{IO, Ref, Resource}
import fs2.Stream
import org.scip_code.scip as wire
import weaver.SimpleIOSuite

/** ADR 0049 decision 4: the indexes of one job are written as one index, each rebased onto
  * the source root, and a path two of them name is one document.
  */
object ScipIndexMergeSuite extends SimpleIOSuite {

  private val SourceRoot: String = "file:///ci/checkout/"

  test("an index rooted below the source root is rebased onto it") {
    val jvm = index("scip-java", "file:///ci/checkout/")(document("src/A.java"))
    val go  = index("scip-go", "file:///ci/checkout/native")(
      document("abc/def/x.go", language = "go"),
      document("./main.go", language = "go")
    )
    Ref.of[IO, Vector[(String, String)]](Vector.empty).flatMap { reads =>
      def texts(root: String): SourceTexts[IO] =
        lookup(path => SourceLookup.Found(s"// $root/$path\n"), reads, root)
      merge(
        input("index.scip", jvm, IndexPlacement("", texts("."))),
        input("native/index.scip", go, IndexPlacement("native", texts("native")))
      ).flatMap { merged =>
        reads.get.map { read =>
          expect.same(
            List(
              "src/A.java"          -> "// ./src/A.java\n",
              "native/abc/def/x.go" -> "// native/abc/def/x.go\n",
              "native/main.go"      -> "// native/./main.go\n"
            ),
            merged.index.getDocumentsList.asScala.toList.map(d => d.getRelativePath -> d.getText)
          ) and
            // Each text is read as its own index names the file, under its own root.
            expect.same(
              Vector("." -> "src/A.java", "native" -> "abc/def/x.go", "native" -> "./main.go"),
              read
            ) and
            expect.same(SourceRoot, merged.index.getMetadata.getProjectRoot) and
            expect.same("scip-java", merged.index.getMetadata.getToolInfo.getName) and
            expect.same(
              Vector(ToolInfo("scip-java", "1"), ToolInfo("scip-go", "1")),
              merged.result.tools
            ) and
            expect.same(3, merged.result.summary.filled) and
            expect.same(0, merged.result.summary.merged) and
            expect.same(
              Some(Set("src/A.java", "native/abc/def/x.go", "native/main.go")),
              merged.asked
            )
        }
      }
    }
  }

  test("one index rooted at the source root comes out byte for byte") {
    val only = index("scip-java", SourceRoot)(
      document("src/A.java").toBuilder.setText("class A {}\n").build,
      document("./src/B.java").toBuilder.setText("class B {}\n").build
    )
    merge(input("index.scip", only, IndexPlacement("", nothing))).map { merged =>
      expect(merged.bytes.sameElements(only)) and
        expect.same(2, merged.result.summary.alreadyPresent)
    }
  }

  test("one index rooted below the source root has its metadata and paths rewritten") {
    val only = index("scip-go", "file:///ci/checkout/native")(
      document("main.go", language = "go").toBuilder.setText("package main\n").build
    )
    merge(input("index.scip", only, IndexPlacement("native", nothing))).map { merged =>
      expect.same(SourceRoot, merged.index.getMetadata.getProjectRoot) and
        expect.same("scip-go", merged.index.getMetadata.getToolInfo.getName) and
        expect.same(
          List("native/main.go" -> "package main\n"),
          merged.index.getDocumentsList.asScala.toList.map(d => d.getRelativePath -> d.getText)
        ) and
        expect.same(Some(Set("native/main.go")), merged.asked)
    }
  }

  test("a path two indexes of one tool name is one document, with the symbols of both") {
    val shared3 = "scip-java maven maven/com.acme/lib_3 1.0 acme/Shared#"
    val shared2 = "scip-java maven maven/com.acme/lib_2.13 1.0 acme/Shared#"
    val any     = "scip-java maven jdk 17 java/lang/Object#"
    // Scala 3's index: a definition, a reference both builds resolve alike, and two locals.
    val scala3 = document("shared/Shared.scala", "scala").toBuilder
      .addOccurrences(occurrence(1, 6, 12, shared3, roles = 1))
      .addOccurrences(occurrence(1, 21, 27, any))
      .addOccurrences(occurrence(2, 6, 7, "local 0", roles = 1))
      .addOccurrences(occurrence(3, 2, 3, "local 1"))
      .addSymbols(information(shared3, relatesTo = List(any)))
      .addSymbols(information("local 0"))
      .addSymbols(information("local 1", enclosing = "local 0"))
      .build
    // Scala 2.13's: the same file, its own package name, and its own numbering of locals.
    val scala2 = document("shared/Shared.scala", "scala").toBuilder
      .addOccurrences(occurrence(1, 6, 12, shared2, roles = 1))
      .addOccurrences(occurrence(1, 21, 27, any))
      .addOccurrences(occurrence(2, 6, 7, "local 0", roles = 1))
      .addOccurrences(occurrence(4, 2, 3, "local 1"))
      .addSymbols(
        information(shared2, relatesTo = List("local 1")).toBuilder
          .setSignatureDocumentation(
            wire.Signature.newBuilder.addOccurrences(occurrence(0, 0, 1, "local 0"))
          )
          .build
      )
      .addSymbols(information("local 0", enclosing = "local 1"))
      .build
    val first  = index("scip-java", SourceRoot)(scala3, document("jvm/Only3.scala", "scala"))
    val second = index("scip-java", SourceRoot)(document("jvm/Only2.scala", "scala"), scala2)
    Ref.of[IO, Vector[(String, String)]](Vector.empty).flatMap { reads =>
      val texts = lookup(_ => SourceLookup.Found("object Shared\n"), reads, "root")
      merge(
        input("scala3.scip", first, IndexPlacement("", texts)),
        input("scala2.scip", second, IndexPlacement("", texts))
      ).flatMap { merged =>
        reads.get.map { read =>
          val documents = merged.index.getDocumentsList.asScala.toList
          val shared    = documents.find(_.getRelativePath == "shared/Shared.scala")
          val symbols   = shared.toList.flatMap(_.getSymbolsList.asScala)
          expect.same(
            Set("shared/Shared.scala", "jvm/Only3.scala", "jvm/Only2.scala"),
            documents.map(_.getRelativePath).toSet
          ) and
            expect.same(3, documents.size) and
            expect.same(
              List(
                (1, 6, shared3, 1),
                (1, 21, any, 0),
                (2, 6, "local 0", 1),
                (3, 2, "local 1", 0),
                (1, 6, shared2, 1),
                // The reference to `Object` both builds have is there once, and the second
                // build's locals are numbered after the first's.
                (2, 6, "local 2", 1),
                (4, 2, "local 3", 0)
              ),
              shared.toList
                .flatMap(_.getOccurrencesList.asScala)
                .map(o =>
                  (
                    o.getSingleLineRange.getLine,
                    o.getSingleLineRange.getStartCharacter,
                    o.getSymbol,
                    o.getSymbolRoles
                  )
                )
            ) and
            expect.same(
              List(shared3, "local 0", "local 1", shared2, "local 2"),
              symbols.map(_.getSymbol)
            ) and
            expect.same(
              List("", "", "local 0", "", "local 3"),
              symbols.map(_.getEnclosingSymbol)
            ) and
            expect.same(
              List("local 3"),
              symbols
                .find(_.getSymbol == shared2)
                .toList
                .flatMap(_.getRelationshipsList.asScala.map(_.getSymbol))
            ) and
            expect.same(
              List("local 2"),
              symbols
                .find(_.getSymbol == shared2)
                .toList
                .flatMap(_.getSignatureDocumentation.getOccurrencesList.asScala.map(_.getSymbol))
            ) and
            expect.same(Some("object Shared\n"), shared.map(_.getText)) and
            // The shared file's text is read once, not once for each index.
            expect.same(1, read.count(_._2 == "shared/Shared.scala")) and
            expect.same(1, merged.result.summary.merged) and
            expect.same(3, merged.result.summary.documents) and
            expect.same(Vector(ToolInfo("scip-java", "1")), merged.result.tools)
        }
      }
    }
  }

  test("a symbol both indexes describe keeps the relationships of both") {
    val shape = "scip-java maven . . acme/Shape#"
    val left  = "scip-java maven . . acme/Left#"
    val right = "scip-java maven . . acme/Right#"
    val one   = document("Shape.scala", "scala").toBuilder
      .addSymbols(information(shape, relatesTo = List(left)).toBuilder.setDisplayName("Shape"))
      .build
    val other = document("./Shape.scala", "scala").toBuilder
      .addSymbols(information(shape, relatesTo = List(left, right)))
      .build
    merge(
      input("a.scip", index("scip-java", SourceRoot)(one), IndexPlacement("", nothing)),
      input("b.scip", index("scip-java", SourceRoot)(other), IndexPlacement("", nothing))
    ).map { merged =>
      val symbols = merged.index.getDocumentsList.asScala.toList.flatMap(_.getSymbolsList.asScala)
      expect.same(List("Shape.scala"), paths(merged)) and
        expect.same(List(shape -> "Shape"), symbols.map(s => s.getSymbol -> s.getDisplayName)) and
        expect.same(
          List(left, right),
          symbols.flatMap(_.getRelationshipsList.asScala.map(_.getSymbol))
        )
    }
  }

  test("three indexes naming one path are still one document") {
    def build(local: Int): Array[Byte] =
      index("scip-java", SourceRoot)(
        document("A.scala", "scala").toBuilder
          .addOccurrences(occurrence(local, 0, 1, s"local $local"))
          .build
      )
    merge(
      input("a.scip", build(4), IndexPlacement("", nothing)),
      input("b.scip", build(0), IndexPlacement("", nothing)),
      input("c.scip", build(2), IndexPlacement("", nothing))
    ).map { merged =>
      expect.same(List("A.scala"), paths(merged)) and
        expect.same(
          List("local 4", "local 5", "local 8"),
          merged.index.getDocumentsList.asScala.toList
            .flatMap(_.getOccurrencesList.asScala.map(_.getSymbol))
        ) and
        expect.same(1, merged.result.summary.merged)
    }
  }

  test("two tools naming one file are refused: that is a wrong root, not a cross-build") {
    refusalOf(
      input(
        "index.scip",
        index("scip-java", SourceRoot)(document("abc/def/X.java")),
        IndexPlacement("", nothing)
      ),
      input(
        "native/index.scip",
        index("scip-go", SourceRoot)(document("abc/def/X.java")),
        IndexPlacement("", nothing)
      )
    ).map { refusal =>
      expect.same(
        Some(
          MergeRefusal.DifferentTools(
            "abc/def/X.java",
            "index.scip",
            "scip-java",
            "native/index.scip",
            "scip-go"
          )
        ),
        refusal
      ) and expect(refusal.exists(_.message.contains("--index <file>=<directory>")))
    }
  }

  test("one tool's two documents in two languages are refused") {
    refusalOf(
      input(
        "a.scip",
        index("scip-java", SourceRoot)(document("src/A", "java")),
        IndexPlacement("", nothing)
      ),
      input(
        "b.scip",
        index("scip-java", SourceRoot)(document("A", "scala")),
        IndexPlacement("src", nothing)
      )
    ).map(refusal =>
      expect.same(
        Some(MergeRefusal.DifferentLanguages("src/A", "a.scip", "java", "b.scip", "scala")),
        refusal
      )
    )
  }

  test("two documents that both carry text are refused when the texts differ, not otherwise") {
    def carrying(text: String): Array[Byte] =
      index("scip-go", SourceRoot)(
        document("main.go", "go").toBuilder.setText(text).build
      )
    val placement = IndexPlacement("", nothing)
    for {
      differ <- refusalOf(
                  input("a.scip", carrying("package a\n"), placement),
                  input("b.scip", carrying("package b\n"), placement)
                )
      same <- merge(
                input("a.scip", carrying("package a\n"), placement),
                input("b.scip", carrying("package a\n"), placement)
              )
      one <- merge(
               input("a.scip", carrying(""), placement),
               input("b.scip", carrying("package b\n"), placement)
             )
    } yield expect.same(
      Some(MergeRefusal.DifferentTexts("main.go", "a.scip", "b.scip")),
      differ
    ) and
      expect.same(
        List("package a\n"),
        same.index.getDocumentsList.asScala.toList.map(_.getText)
      ) and
      // The text one index embedded is the document's; nothing is read for it.
      expect.same(List("package b\n"), one.index.getDocumentsList.asScala.toList.map(_.getText)) and
      expect.same(1, one.result.summary.alreadyPresent)
  }

  test("two documents counting columns in different units are refused") {
    def counting(encoding: wire.PositionEncoding): Array[Byte] =
      index("scip-go", SourceRoot)(
        document("main.go", "go").toBuilder.setPositionEncoding(encoding).build
      )
    refusalOf(
      input(
        "a.scip",
        counting(wire.PositionEncoding.UTF8CodeUnitOffsetFromLineStart),
        IndexPlacement("", nothing)
      ),
      input(
        "b.scip",
        counting(wire.PositionEncoding.UTF16CodeUnitOffsetFromLineStart),
        IndexPlacement("", nothing)
      )
    ).map(refusal =>
      expect.same(Some(MergeRefusal.DifferentEncodings("main.go", "a.scip", "b.scip")), refusal)
    )
  }

  test("every index's external symbols are kept, and only the first metadata") {
    def external(symbol: String): wire.SymbolInformation =
      wire.SymbolInformation.newBuilder.setSymbol(symbol).build
    val first = wire.Index.newBuilder
      .setMetadata(metadata("scip-java", SourceRoot))
      .addDocuments(document("A.java"))
      .addExternalSymbols(external("scip-java maven jdk 17 java/lang/Object#"))
      .build
    val second = wire.Index.newBuilder
      .setMetadata(metadata("scip-go", "file:///ci/checkout/native/"))
      .addDocuments(document("main.go", "go"))
      .addExternalSymbols(external("scip-go gomod example.com/m v1 `example.com/m`/M#"))
      .build
    merge(
      input("a.scip", first.toByteArray, IndexPlacement("", nothing)),
      input("b.scip", second.toByteArray, IndexPlacement("native", nothing))
    ).map { merged =>
      expect.same(
        List(
          "scip-java maven jdk 17 java/lang/Object#",
          "scip-go gomod example.com/m v1 `example.com/m`/M#"
        ),
        merged.index.getExternalSymbolsList.asScala.toList.map(_.getSymbol)
      ) and
        expect.same(metadata("scip-java", SourceRoot), merged.index.getMetadata) and
        expect.same(List("A.java", "native/main.go"), paths(merged))
    }
  }

  test("the merged index reads as one index") {
    val shared = document("shared/S.scala", "scala")
    merge(
      input(
        "a.scip",
        index("scip-java", SourceRoot)(shared, document("a/A.scala", "scala")),
        IndexPlacement("", nothing)
      ),
      input(
        "b.scip",
        index("scip-java", SourceRoot)(shared, document("b/B.scala", "scala")),
        IndexPlacement("", nothing)
      )
    ).flatMap(merged => ScipIndexReader.readAll(ByteArrayInputStream(merged.bytes))).map { read =>
      expect.same(SourceRoot, read.metadata.projectRoot) and
        expect.same(
          Set("shared/S.scala", "a/A.scala", "b/B.scala"),
          read.documents.map(_.relativePath).toSet
        ) and expect.same(3, read.documents.size)
    }
  }

  test("among several indexes, one that cannot be read is named") {
    val good = index("scip-java", SourceRoot)(document("A.java"))
    val bad  = wire.Index.newBuilder.addDocuments(document("B.java")).build.toByteArray
    refusalOf(
      input("good.scip", good, IndexPlacement("", nothing)),
      input("shard.scip", bad, IndexPlacement("", nothing))
    ).map(refusal =>
      expect.same(
        Some(MergeRefusal.Unreadable("shard.scip", ScipIndexError.NotAnAggregatedIndex)),
        refusal
      )
    )
  }

  test("an index that cannot be placed fails the merge before anything is written") {
    val out    = ByteArrayOutputStream()
    val placed = input(
      "a.scip",
      index("scip-java", SourceRoot)(document("A.java")),
      IndexPlacement("", nothing)
    )
    val lost = ScipIndexMerge.Input(
      "b.scip",
      Resource.eval(
        IO(ByteArrayInputStream(index("scip-go", "file:///elsewhere")(document("b.go", "go"))))
      ),
      _ => IO.raiseError(IllegalArgumentException("cannot tell where b.scip is rooted"))
    )
    ScipIndexMerge
      .merge(NonEmptyList.of(placed, lost), out, SourceRoot, nothing)
      .attempt
      .map {
        case Left(failure) =>
          expect(failure.getMessage.contains("cannot tell where b.scip is rooted")) and
            expect.same(0, out.size)
        case Right(_) => failure("expected the merge to fail")
      }
  }

  test("all packages local: every package a document defines is written under its local name") {
    val gen      = "scip-java maven maven/com.acme/generated_3 0.1.0 orders/OrdersApiGen#"
    val method   = "scip-java maven maven/com.acme/generated_3 0.1.0 orders/OrdersApiGen#get()."
    val impl     = "scip-java maven maven/com.acme/service_3 0.1.0 acme/OrdersImpl#"
    val implGet  = "scip-java maven maven/com.acme/service_3 0.1.0 acme/OrdersImpl#get()."
    val shape    = "scip-smithy maven maven/com.acme/orders 2.4.0 orders/OrdersApi#"
    val library  = "scip-java maven maven/org.typelevel/cats-core_3 2.13.0 cats/Functor#"
    val any      = "scip-java maven jdk 17 java/lang/Object#"
    val localGen = "scip-java maven ./maven/com.acme/generated . orders/OrdersApiGen#"
    val localGet = "scip-java maven ./maven/com.acme/generated . orders/OrdersApiGen#get()."
    val localImp = "scip-java maven ./maven/com.acme/service . acme/OrdersImpl#"
    val localIm2 = "scip-java maven ./maven/com.acme/service . acme/OrdersImpl#get()."

    val generated = document("gen/OrdersApiGen.scala", "scala").toBuilder
      .addOccurrences(occurrence(1, 6, 18, gen, roles = 1))
      .addOccurrences(occurrence(2, 6, 9, method, roles = 1))
      // The bridge's edge (ADR 0048): to a shape of a dependency's model.
      .addSymbols(information(gen, relatesTo = List(shape, any)))
      .addSymbols(information(method, enclosing = gen))
      .build
    val service = document("src/OrdersImpl.scala", "scala").toBuilder
      .addOccurrences(occurrence(1, 6, 16, impl, roles = 1))
      .addOccurrences(occurrence(1, 25, 37, gen))
      .addOccurrences(occurrence(2, 6, 9, implGet, roles = 1))
      .addOccurrences(occurrence(3, 4, 11, library))
      .addOccurrences(occurrence(4, 2, 3, "local 0", roles = 1))
      .addSymbols(information(impl, relatesTo = List(gen)))
      .addSymbols(
        information(implGet, relatesTo = List(method), enclosing = impl).toBuilder
          .setSignatureDocumentation(
            wire.Signature.newBuilder.addOccurrences(occurrence(0, 0, 12, gen))
          )
          .build
      )
      // Described here, defined nowhere in the index: a dependency's.
      .addSymbols(information(library))
      .build
    val only = wire.Index.newBuilder
      .setMetadata(metadata("scip-java", SourceRoot))
      .addDocuments(generated)
      .addDocuments(service)
      .addExternalSymbols(information(gen, relatesTo = List(shape)))
      .addExternalSymbols(information(library, relatesTo = List(any)))
      .build
      .toByteArray

    mergeLocal(input("index.scip", only, IndexPlacement("", nothing))).map { merged =>
      val documents                                             = merged.index.getDocumentsList.asScala.toList
      val written                                               = documents.map(d => d.getRelativePath -> d).toMap
      def relations(path: String, symbol: String): List[String] =
        written(path).getSymbolsList.asScala.toList
          .filter(_.getSymbol == symbol)
          .flatMap(_.getRelationshipsList.asScala.toList.map(_.getSymbol))

      expect.same(
        Vector("maven/com.acme/generated_3" -> "0.1.0", "maven/com.acme/service_3" -> "0.1.0"),
        merged.result.localPackages
      ) and
        // Nothing is left under either package's name, and nothing else moved.
        expect.same(
          Set(localGen, localGet, localImp, localIm2, shape, library, any, "local 0"),
          symbolsNamed(merged.index)
        ) and
        expect.same(
          List(localImp -> 1, localGen -> 0, localIm2 -> 1, library -> 0, "local 0" -> 1),
          written("src/OrdersImpl.scala").getOccurrencesList.asScala.toList
            .map(o => o.getSymbol -> o.getSymbolRoles)
        ) and
        // An edge inside the repository keeps both ends; one to a dependency keeps its target.
        expect.same(List(localGen), relations("src/OrdersImpl.scala", localImp)) and
        expect.same(List(localGet), relations("src/OrdersImpl.scala", localIm2)) and
        expect.same(List(shape, any), relations("gen/OrdersApiGen.scala", localGen)) and
        expect.same(
          List(localGen),
          written("src/OrdersImpl.scala").getSymbolsList.asScala.toList
            .filter(_.getSymbol == localIm2)
            .flatMap(_.getSignatureDocumentation.getOccurrencesList.asScala.map(_.getSymbol))
        ) and
        expect.same(
          List(localGen -> List(shape), library -> List(any)),
          merged.index.getExternalSymbolsList.asScala.toList
            .map(s => s.getSymbol -> s.getRelationshipsList.asScala.toList.map(_.getSymbol))
        )
    }
  }

  test("all packages local: an index that defines nothing comes out byte for byte") {
    val library = "scip-java maven maven/org.typelevel/cats-core_3 2.13.0 cats/Functor#"
    val only    = wire.Index.newBuilder
      .setMetadata(metadata("scip-java", SourceRoot))
      .addDocuments(
        document("src/A.scala", "scala").toBuilder
          .setText("val a = 1\n")
          .addOccurrences(occurrence(1, 4, 11, library))
          // Already local: neither the sentinel nor a local package is one to name.
          .addOccurrences(occurrence(2, 6, 7, "scip-java maven . . acme/A#", roles = 1))
          .addOccurrences(
            occurrence(3, 6, 7, "scip-java maven ./maven/com.acme/app . acme/B#", roles = 1)
          )
          .addSymbols(information(library))
      )
      .addExternalSymbols(information(library))
      .build
      .toByteArray
    mergeLocal(input("index.scip", only, IndexPlacement("", nothing))).map { merged =>
      expect(merged.bytes.sameElements(only)) and
        expect.same(Vector.empty[(String, String)], merged.result.localPackages)
    }
  }

  test("all packages local: two builds' symbols for one definition are written once") {
    val shared3                                              = "scip-java maven maven/com.acme/lib_3 1.0 acme/Shared#"
    val shared2                                              = "scip-java maven maven/com.acme/lib_2.13 1.0 acme/Shared#"
    val local                                                = "scip-java maven ./maven/com.acme/lib . acme/Shared#"
    val any                                                  = "scip-java maven jdk 17 java/lang/Object#"
    val other                                                = "scip-java maven jdk 17 java/io/Serializable#"
    def build(symbol: String, parent: String): wire.Document =
      document("shared/Shared.scala", "scala").toBuilder
        .addOccurrences(occurrence(1, 6, 12, symbol, roles = 1))
        .addOccurrences(occurrence(5, 2, 8, symbol))
        .addSymbols(information(symbol, relatesTo = List(parent)))
        .build
    // One index that holds both builds' symbols in one document, as scip-java's aggregator
    // writes a source two platforms share, and the same two builds as two indexes.
    val aggregated = document("shared/Shared.scala", "scala").toBuilder
      .addAllOccurrences(build(shared3, any).getOccurrencesList)
      .addAllOccurrences(build(shared2, other).getOccurrencesList)
      .addAllSymbols(build(shared3, any).getSymbolsList)
      .addAllSymbols(build(shared2, other).getSymbolsList)
      .build
    def check(merged: Merged) = {
      val document = merged.index.getDocumentsList.asScala.toList.head
      expect.same(1, merged.index.getDocumentsCount) and
        expect.same(
          List(local -> 1, local -> 0),
          document.getOccurrencesList.asScala.toList.map(o => o.getSymbol -> o.getSymbolRoles)
        ) and
        expect.same(
          List(local -> List(any, other)),
          document.getSymbolsList.asScala.toList
            .map(s => s.getSymbol -> s.getRelationshipsList.asScala.toList.map(_.getSymbol))
        ) and
        expect.same(
          Vector("maven/com.acme/lib_2.13" -> "1.0", "maven/com.acme/lib_3" -> "1.0"),
          merged.result.localPackages
        )
    }
    for {
      one <- mergeLocal(
               input(
                 "index.scip",
                 index("scip-java", SourceRoot)(aggregated),
                 IndexPlacement("", nothing)
               )
             )
      two <- mergeLocal(
               input(
                 "3.scip",
                 index("scip-java", SourceRoot)(build(shared3, any)),
                 IndexPlacement("", nothing)
               ),
               input(
                 "2.13.scip",
                 index("scip-java", SourceRoot)(build(shared2, other)),
                 IndexPlacement("", nothing)
               )
             )
    } yield check(one) and check(two)
  }

  test("all packages local: one index that names a path twice still writes two documents") {
    val symbol = "scip-java maven maven/com.acme/app 1.0 acme/A#"
    val twice  = index("scip-java", SourceRoot)(
      document("A.java").toBuilder.addOccurrences(occurrence(1, 6, 7, symbol, roles = 1)).build,
      document("A.java").toBuilder.addOccurrences(occurrence(9, 6, 7, symbol)).build
    )
    mergeLocal(input("index.scip", twice, IndexPlacement("", nothing))).map { merged =>
      expect.same(List("A.java", "A.java"), paths(merged)) and
        expect.same(
          Set("scip-java maven ./maven/com.acme/app . acme/A#"),
          symbolsNamed(merged.index)
        )
    }
  }

  test("all packages local: two modules that define one name stay two symbols") {
    // What the sentinel alone would merge: each service of a repository has its `Main`.
    val api    = "scip-java maven maven/com.acme/api_3 1.0 acme/Main#"
    val worker = "scip-java maven maven/com.acme/worker_3 1.0 acme/Main#"
    val both   = index("scip-java", SourceRoot)(
      document("api/Main.scala", "scala").toBuilder
        .addOccurrences(occurrence(1, 7, 11, api, roles = 1))
        .build,
      document("worker/Main.scala", "scala").toBuilder
        .addOccurrences(occurrence(1, 7, 11, worker, roles = 1))
        .addOccurrences(occurrence(9, 2, 6, worker))
        .build
    )
    mergeLocal(input("index.scip", both, IndexPlacement("", nothing))).map { merged =>
      val named = merged.index.getDocumentsList.asScala.toList
        .map(d =>
          d.getRelativePath -> d.getOccurrencesList.asScala.toList.map(_.getSymbol).distinct
        )
      expect.same(
        List(
          "api/Main.scala"    -> List("scip-java maven ./maven/com.acme/api . acme/Main#"),
          "worker/Main.scala" -> List("scip-java maven ./maven/com.acme/worker . acme/Main#")
        ),
        named
      )
    }
  }

  /** What a merge wrote, and the paths [[SourceTexts.unindexed]] was asked with. */
  private final case class Merged(
      bytes: Array[Byte],
      result: ScipIndexMerge.Result,
      asked: Option[Set[String]]
  ) {
    def index: wire.Index = wire.Index.parseFrom(bytes)
  }

  private def paths(merged: Merged): List[String] =
    merged.index.getDocumentsList.asScala.toList.map(_.getRelativePath)

  private def merge(first: ScipIndexMerge.Input, rest: ScipIndexMerge.Input*): IO[Merged] =
    merging(allPackagesLocal = false)(first, rest*)

  /** A merge for a repository that publishes nothing (ADR 0053). */
  private def mergeLocal(first: ScipIndexMerge.Input, rest: ScipIndexMerge.Input*): IO[Merged] =
    merging(allPackagesLocal = true)(first, rest*)

  /** Every symbol the merged index names, anywhere. */
  private def symbolsNamed(index: wire.Index): Set[String] = {
    def of(symbol: wire.SymbolInformation): List[String] =
      symbol.getSymbol :: symbol.getEnclosingSymbol ::
        symbol.getRelationshipsList.asScala.toList.map(_.getSymbol) :::
        symbol.getSignatureDocumentation.getOccurrencesList.asScala.toList.map(_.getSymbol)
    val documents = index.getDocumentsList.asScala.toList.flatMap { document =>
      document.getOccurrencesList.asScala.toList.map(_.getSymbol) :::
        document.getSymbolsList.asScala.toList.flatMap(of)
    }
    (documents ::: index.getExternalSymbolsList.asScala.toList.flatMap(of)).filter(_.nonEmpty).toSet
  }

  private def merging(
      allPackagesLocal: Boolean
  )(first: ScipIndexMerge.Input, rest: ScipIndexMerge.Input*): IO[Merged] =
    Ref.of[IO, Option[Set[String]]](None).flatMap { asked =>
      val checkout = new SourceTexts[IO] {
        override def read(relativePath: String): IO[SourceLookup] =
          IO.raiseError(IllegalStateException("the checkout's own read is not used"))
        override def unindexed(named: Set[String]): Stream[IO, UnindexedFile] =
          Stream.exec(asked.set(Some(named)))
        override def untracked(named: Set[String]): IO[Option[Set[String]]] = IO.none
      }
      val out = ByteArrayOutputStream()
      for {
        result <- ScipIndexMerge.merge(
                    NonEmptyList(first, rest.toList),
                    out,
                    SourceRoot,
                    checkout,
                    allPackagesLocal
                  )
        named <- asked.get
      } yield Merged(out.toByteArray, result, named)
    }

  private def refusalOf(
      first: ScipIndexMerge.Input,
      rest: ScipIndexMerge.Input*
  ): IO[Option[MergeRefusal]] =
    merge(first, rest*).attempt.map {
      case Left(ScipIndexMergeException(refusal)) => Some(refusal)
      case _                                      => None
    }

  /** An index that can be opened as often as the merge asks. */
  private def input(
      name: String,
      bytes: Array[Byte],
      placement: IndexPlacement
  ): ScipIndexMerge.Input =
    ScipIndexMerge.Input(
      name,
      Resource.eval(IO(ByteArrayInputStream(bytes))),
      _ => IO.pure(placement)
    )

  private val nothing: SourceTexts[IO] =
    new SourceTexts[IO] {
      override def read(relativePath: String): IO[SourceLookup]             = IO.pure(SourceLookup.Missing)
      override def unindexed(named: Set[String]): Stream[IO, UnindexedFile] = Stream.empty
      override def untracked(named: Set[String]): IO[Option[Set[String]]]   = IO.none
    }

  /** Sources that answer every read, and note it as `(root, path)`. */
  private def lookup(
      find: String => SourceLookup,
      reads: Ref[IO, Vector[(String, String)]],
      root: String
  ): SourceTexts[IO] =
    new SourceTexts[IO] {
      override def read(relativePath: String): IO[SourceLookup] =
        reads.update(_ :+ (root -> relativePath)).as(find(relativePath))
      override def unindexed(named: Set[String]): Stream[IO, UnindexedFile] = Stream.empty
      override def untracked(named: Set[String]): IO[Option[Set[String]]]   = IO.none
    }

  private def metadata(tool: String, projectRoot: String): wire.Metadata =
    wire.Metadata.newBuilder
      .setProjectRoot(projectRoot)
      .setToolInfo(wire.ToolInfo.newBuilder.setName(tool).setVersion("1"))
      .build

  private def index(tool: String, projectRoot: String)(documents: wire.Document*): Array[Byte] =
    wire.Index.newBuilder
      .setMetadata(metadata(tool, projectRoot))
      .addAllDocuments(documents.asJava)
      .build
      .toByteArray

  private def document(path: String, language: String = "java"): wire.Document =
    wire.Document.newBuilder.setRelativePath(path).setLanguage(language).build

  private def occurrence(
      line: Int,
      start: Int,
      end: Int,
      symbol: String,
      roles: Int = 0
  ): wire.Occurrence =
    wire.Occurrence.newBuilder
      .setSymbol(symbol)
      .setSymbolRoles(roles)
      .setSingleLineRange(
        wire.SingleLineRange.newBuilder.setLine(line).setStartCharacter(start).setEndCharacter(end)
      )
      .build

  private def information(
      symbol: String,
      relatesTo: List[String] = Nil,
      enclosing: String = ""
  ): wire.SymbolInformation =
    wire.SymbolInformation.newBuilder
      .setSymbol(symbol)
      .setEnclosingSymbol(enclosing)
      .addAllRelationships(
        relatesTo
          .map(target =>
            wire.Relationship.newBuilder.setSymbol(target).setIsImplementation(true).build
          )
          .asJava
      )
      .build
}
