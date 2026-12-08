package horizon.viewer

import weaver.FunSuite

/** The viewer's behavior without a page: what each action does to the state, and which
  * requests it asks for.
  */
object ViewerSuite extends FunSuite {

  private val address = Address("acme", "app", "a" * 40, "src/App.java")
  private val token   = Token(3, 4, 9)
  private val other   = Token(5, 0, 2)

  private def at(path: String, line: Int, hostUrl: Option[String]): Location =
    Location(
      "acme",
      "lib",
      path,
      "b" * 40,
      Range(line, 0, line, 1),
      hostUrl,
      s"https://horizon.example.com/view/acme/lib/${"b" * 40}/$path#L${line + 1}"
    )

  private val file =
    File("a" * 40, Some("refs/heads/main"), Some("java"), "x", Some(true), None, Nil)

  private def run(state: State, actions: Action*): (State, List[Effect]) =
    actions.foldLeft((state, List.empty[Effect])) { case ((state, _), action) =>
      Viewer.update(state, action)
    }

  private val (start, startEffects) = Viewer.initial(address, Some(7))
  private val loaded                = Viewer.update(start, Action.FileLoaded(Right(Some(file))))._1

  test("the page asks for its file, and shows the address's line once it is in") {
    val (state, effects) = Viewer.update(start, Action.FileLoaded(Right(Some(file))))
    expect.same(List(Effect.LoadFile(address)), startEffects) and
      expect.same(Remote.Loaded(Some(file)), state.file) and
      expect.same(List(Effect.Reveal(7)), effects)
  }

  test("a file Horizon does not have is said so, and no line is sought") {
    val (state, effects) = Viewer.update(start, Action.FileLoaded(Right(None)))
    expect.same(Remote.Loaded(None), state.file) and expect.same(Nil, effects)
  }

  test("a click selects the token and asks what it is") {
    val (state, effects) = Viewer.update(loaded, Action.TokenClicked(token, jump = false))
    expect.same(Some(Selection(token, Remote.Loading, None)), state.selection) and
      expect.same(List(Effect.LoadSymbol(address, token, jump = false)), effects)
  }

  test("Ctrl/Cmd-click goes to a single definition in the viewer, whatever its host") {
    val only         = at("src/Lib.java", 9, Some("https://ghe.example.com/x"))
    val info         = SymbolInfo(None, List(only))
    val (_, effects) = run(
      loaded,
      Action.TokenClicked(token, jump = true),
      Action.SymbolLoaded(token, Right(info), jump = true)
    )
    val (_, twoChoices) = run(
      loaded,
      Action.TokenClicked(token, jump = true),
      Action.SymbolLoaded(token, Right(info.copy(definitions = List(only, only))), jump = true)
    )
    expect.same(List(Effect.Navigate(only.horizonUrl)), effects) and
      expect.same(Nil, twoChoices)
  }

  test("an answer for a token since left is dropped") {
    val (state, _) = run(
      loaded,
      Action.TokenClicked(token, jump = false),
      Action.TokenClicked(other, jump = false),
      Action.SymbolLoaded(token, Right(SymbolInfo(None, Nil)), jump = false)
    )
    expect.same(Some(Selection(other, Remote.Loading, None)), state.selection)
  }

  test("references load a page at a time, appending, until there is no cursor") {
    val first                  = at("A.java", 1, None)
    val second                 = at("B.java", 2, None)
    val (afterFirst, firstAsk) = run(
      loaded,
      Action.TokenClicked(token, jump = false),
      Action.FindReferences
    )
    val (paged, _) =
      Viewer.update(
        afterFirst,
        Action.ReferencesLoaded(token, Right(ReferencesPage(2, List(first), Some("c1"))))
      )
    val (more, moreAsk) = Viewer.update(paged, Action.MoreReferences)
    val (done, _)       =
      Viewer.update(
        more,
        Action.ReferencesLoaded(token, Right(ReferencesPage(2, List(second), None)))
      )
    val (_, nothingMore) = Viewer.update(done, Action.MoreReferences)
    expect.same(List(Effect.LoadReferences(address, token, None)), firstAsk) and
      expect.same(List(Effect.LoadReferences(address, token, Some("c1"))), moreAsk) and
      expect.same(
        Some(References(Some(2), List(first, second), None, loading = false, None)),
        done.selection.flatMap(_.references)
      ) and
      expect.same(Nil, nothingMore)
  }

  test("a failed page keeps what was loaded and says why") {
    val (state, _) = run(
      loaded,
      Action.TokenClicked(token, jump = false),
      Action.FindReferences,
      Action.ReferencesLoaded(token, Left("Horizon answered 502"))
    )
    expect.same(
      Some(References(None, Nil, None, loading = false, Some("Horizon answered 502"))),
      state.selection.flatMap(_.references)
    )
  }

  test("a new line in the address is shown; Escape lets go of the token") {
    val (chosen, effects) = Viewer.update(loaded, Action.LineChosen(Some(2)))
    val (dismissed, _)    = run(loaded, Action.TokenClicked(token, jump = false), Action.Dismiss)
    expect.same(Some(2), chosen.line) and
      expect.same(List(Effect.Reveal(2)), effects) and
      expect.same(None, dismissed.selection)
  }
}
