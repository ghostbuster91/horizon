package horizon.browser

import io.circe.parser.decode
import io.circe.syntax.*
import weaver.SimpleIOSuite

object SettingsSuite extends SimpleIOSuite {

  pureTest("an address reduces to its origin, https assumed for a bare host") {
    expect.all(
      Origin.parse("https://horizon.example.com/graphiql?x=1") == Right(
        "https://horizon.example.com"
      ),
      Origin.parse("  ghe.example.com/  ") == Right("https://ghe.example.com"),
      Origin.parse("http://localhost:8080") == Right("http://localhost:8080")
    )
  }

  pureTest("an empty, unparseable or non-http address is refused") {
    expect.all(
      Origin.parse("").isLeft,
      Origin.parse("https://exa mple.com").isLeft,
      Origin.parse("ftp://files.example.com").isLeft
    )
  }

  pureTest("a match pattern covers the host on every port") {
    expect.all(
      Origin.parse("http://localhost:8080").map(Origin.pattern) == Right("http://localhost/*"),
      Origin.parse("https://ghe.example.com").map(Origin.pattern) == Right(
        "https://ghe.example.com/*"
      )
    )
  }

  pureTest("a page is GHE's only at exactly its origin") {
    val settings = Settings(None, Origin.parse("https://ghe.example.com").toOption, None)
    expect.all(
      settings.isGhePage("https://ghe.example.com/org/repo/blob/main/A.java#L3"),
      !settings.isGhePage("http://ghe.example.com/org/repo"),
      !settings.isGhePage("https://ghe.example.com:8443/org/repo"),
      !settings.isGhePage("https://www.ghe.example.com/org/repo"),
      !settings.isGhePage("chrome://extensions"),
      !settings.isGhePage("not a url"),
      !Settings.empty.isGhePage("https://ghe.example.com/org/repo")
    )
  }

  pureTest("settings and messages survive their JSON") {
    val settings = Settings(
      Origin.parse("https://horizon.example.com").toOption,
      Origin.parse("https://ghe.example.com").toOption,
      Some(Session("hzs_secret", "octo"))
    )
    val query: ToBackground = ToBackground.Query("Hover", Map("line" -> 3).asJson)
    val answer: Answer      = Answer.Failed("nope")
    expect.all(
      decode[Settings](settings.asJson.noSpaces) == Right(settings),
      decode[ToBackground](query.asJson.noSpaces) == Right(query),
      decode[Answer](answer.asJson.noSpaces) == Right(answer)
    )
  }
}
