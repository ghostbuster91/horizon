package horizon.browser

import weaver.SimpleIOSuite

/** The api keys its persisted queries by the JVM's SHA-256 of the UTF-8 text; WebCrypto has
  * to give the same digest or no query of the extension's is ever found.
  */
object HashSuite extends SimpleIOSuite {

  test("WebCrypto's SHA-256 is the standard one, over UTF-8") {
    for {
      abc    <- HorizonClient.sha256Hex("abc")
      polish <- HorizonClient.sha256Hex("zażółć")
    } yield expect.all(
      abc == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
      polish == "7eefe5e3046c86cec19ce1215e0a04724124d948468005a1ebc4adf2643bea13"
    )
  }
}
