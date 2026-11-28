package horizon.auth

import weaver.SimpleIOSuite

object SessionTokenSuite extends SimpleIOSuite {

  test("a cookie value round-trips back to the same lookup hash") {
    SessionToken.generate.map { token =>
      val rehydrated = SessionToken.fromCookieValue(token.cookieValue)
      expect.same(Right(token.lookupHash), rehydrated.map(_.lookupHash))
    }
  }

  test("two generated tokens have different cookie values and different lookup hashes") {
    for {
      a <- SessionToken.generate
      b <- SessionToken.generate
    } yield expect.all(a.cookieValue != b.cookieValue, a.lookupHash != b.lookupHash)
  }

  pureTest("a value that isn't 32 bytes of base64url is rejected") {
    expect(SessionToken.fromCookieValue("short").isLeft)
  }

  pureTest("garbage that isn't valid base64url is rejected rather than throwing") {
    expect(SessionToken.fromCookieValue("not!valid!base64!!!").isLeft)
  }
}
