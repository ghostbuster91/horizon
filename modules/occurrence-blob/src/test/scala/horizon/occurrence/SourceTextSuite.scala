package horizon.occurrence

import com.github.luben.zstd.Zstd
import scodec.bits.ByteVector
import weaver.SimpleIOSuite

object SourceTextSuite extends SimpleIOSuite {

  pureTest("text round-trips, including non-ASCII") {
    val text = "class Café {\n  // naïve ✓\n}\n"
    expect.same(Right(text), SourceText.decode(SourceText.encode(text)))
  }

  pureTest("an empty file round-trips") {
    expect.same(Right(""), SourceText.decode(SourceText.encode("")))
  }

  pureTest("the blob sha is git's, as `git hash-object` gives it") {
    // printf 'hello\n' | git hash-object --stdin
    expect.same(
      "ce013625030ba8dba906f756967f9e9ca394464a",
      SourceText.factsOf("hello\n").gitBlobSha
    ) and
      // git hash-object /dev/null
      expect.same("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", SourceText.factsOf("").gitBlobSha)
  }

  pureTest("lines are counted as an editor counts them") {
    expect.same(0, SourceText.factsOf("").lineCount) and
      expect.same(1, SourceText.factsOf("one").lineCount) and
      expect.same(1, SourceText.factsOf("one\n").lineCount) and
      expect.same(2, SourceText.factsOf("one\ntwo").lineCount) and
      expect.same(3, SourceText.factsOf("one\n\nthree\n").lineCount)
  }

  pureTest("bytes that are not a zstd frame are malformed, not an exception") {
    SourceText.decode(ByteVector.encodeUtf8("class A {}").fold(throw _, identity)) match {
      case Left(SourceTextError.Malformed(_)) => success
      case other                              => failure(s"expected Malformed, got $other")
    }
  }

  pureTest("a truncated frame is malformed") {
    val stored = SourceText.encode("x" * 10000 + "y")
    SourceText.decode(stored.take(stored.size / 2)) match {
      case Left(SourceTextError.Malformed(_)) => success
      case other                              => failure(s"expected Malformed, got $other")
    }
  }

  pureTest("an empty stored object is malformed, not an exception") {
    SourceText.decode(ByteVector.empty) match {
      case Left(SourceTextError.Malformed(_)) => success
      case other                              => failure(s"expected Malformed, got $other")
    }
  }

  pureTest("a frame claiming more than the limit is refused before decompressing") {
    val huge = Zstd.compress(Array.fill[Byte](SourceText.MaxUncompressedBytes + 1)(' '))
    SourceText.decode(ByteVector.view(huge)) match {
      case Left(SourceTextError.TooLarge(claimed)) =>
        expect.same(SourceText.MaxUncompressedBytes.toLong + 1, claimed)
      case other => failure(s"expected TooLarge, got $other")
    }
  }

  pureTest("prepare enforces the same ceiling as decode") {
    val oversized = "a" * (SourceText.MaxUncompressedBytes + 1)
    SourceText.prepare(oversized) match {
      case Left(SourceTextError.TooLarge(claimed)) =>
        expect.same(SourceText.MaxUncompressedBytes.toLong + 1, claimed)
      case other => failure(s"expected TooLarge, got $other")
    }
  }
}
