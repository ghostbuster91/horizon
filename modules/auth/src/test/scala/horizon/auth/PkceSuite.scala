package horizon.auth

import weaver.SimpleIOSuite

/** RFC 7636's PKCE pair, both the shape it requires and the one worked example the RFC
  * itself publishes (Appendix B) — a golden vector that pins [[Pkce.challengeFor]] to the
  * exact transform the spec means, not just "some SHA-256 of something".
  */
object PkceSuite extends SimpleIOSuite {

  test("a generated verifier is 43 characters of the base64url alphabet, RFC 7636's minimum width") {
    Pkce.generateVerifier.map { verifier =>
      expect.all(
        verifier.length == 43,
        verifier.forall(c => c.isLetterOrDigit || c == '-' || c == '_')
      )
    }
  }

  test("two generated verifiers are not the same string") {
    for {
      a <- Pkce.generateVerifier
      b <- Pkce.generateVerifier
    } yield expect(a != b)
  }

  pureTest("the RFC 7636 Appendix B worked example") {
    val verifier  = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    expect.same(challenge, Pkce.challengeFor(verifier))
  }

  pureTest("the challenge is a pure function of the verifier") {
    expect.same(Pkce.challengeFor("same-verifier"), Pkce.challengeFor("same-verifier"))
  }

  pureTest("different verifiers produce different challenges") {
    expect(Pkce.challengeFor("verifier-one") != Pkce.challengeFor("verifier-two"))
  }
}
