package horizon.admin

import io.circe.parser.parse
import weaver.SimpleIOSuite

/** The panel's behavior without a page: what each action does to the state, and which
  * requests it asks for.
  */
object PanelSuite extends SimpleIOSuite {

  private val guava = Coordinates("com.google.guava", "guava")
  private val junit = Coordinates("junit", "junit")
  private val slf4j = Coordinates("org.slf4j", "slf4j-api")
  private val cats  = Coordinates("org.typelevel", "cats-core")

  private def library(of: Coordinates, uses: Int, approved: Boolean, state: VersionState) =
    Library(
      of,
      approved,
      Option.when(approved)("octocat"),
      uses,
      List(Version("1.0", uses, state, None))
    )

  private val listed: List[Library] =
    List(
      library(guava, 9, approved = false, VersionState.NotApproved),
      library(slf4j, 5, approved = true, VersionState.Failed),
      library(cats, 3, approved = true, VersionState.Queued),
      library(junit, 2, approved = false, VersionState.NotApproved)
    )

  /** The panel once both lists are in. */
  private val ready: State = {
    val (start, _)  = Panel.initial
    val (loaded, _) = Panel.update(start, Action.LibrariesLoaded(0, Right(listed)))
    Panel.update(loaded, Action.ApprovalsLoaded(Right(Nil)))._1
  }

  private def run(state: State, actions: Action*): (State, List[Effect]) =
    actions.foldLeft((state, List.empty[Effect])) { case ((current, _), action) =>
      Panel.update(current, action)
    }

  pureTest("it starts by asking who is signed in and for both lists") {
    val (state, effects) = Panel.initial
    expect.all(
      state.libraries == Remote.Loading,
      effects == List(Effect.LoadViewer, Effect.LoadLibraries("", 0), Effect.LoadApprovals)
    )
  }

  pureTest("the list shows what is not approved, most used first, until asked otherwise") {
    val byName = run(ready, Action.ShowOnly(Show.All), Action.SortBy(Order.Name))._1
    expect.all(
      ready.shown.map(_.coordinates) == List(guava, junit),
      run(ready, Action.ShowOnly(Show.InProgress))._1.shown.map(_.coordinates) == List(cats),
      run(ready, Action.ShowOnly(Show.Failed))._1.shown.map(_.coordinates) == List(slf4j),
      byName.shown.map(_.coordinates) == List(guava, junit, slf4j, cats)
    )
  }

  pureTest("typing searches once it pauses, and an older answer never lands over a newer") {
    val (typed, first)  = run(ready, Action.Typed("gu"))
    val (again, second) = Panel.update(typed, Action.Typed("guava"))
    val (stale, _)      = Panel.update(again, Action.SearchDue(typed.search))
    val (due, load)     = Panel.update(again, Action.SearchDue(again.search))
    val late            = Panel.update(due, Action.LibrariesLoaded(typed.search, Right(Nil)))._1
    val current         =
      Panel.update(due, Action.LibrariesLoaded(again.search, Right(listed.take(1))))._1
    expect.all(
      first == List(Effect.After(Panel.SearchPause, Action.SearchDue(typed.search))),
      second == List(Effect.After(Panel.SearchPause, Action.SearchDue(again.search))),
      stale == again,
      load == List(Effect.LoadLibraries("guava", again.search)),
      late.libraries == Remote.Loaded(listed),
      current.libraries == Remote.Loaded(listed.take(1))
    )
  }

  pureTest("only a library that is not approved can be ticked, and ticking all ticks those shown") {
    val ticked = run(ready, Action.Toggle(guava), Action.Toggle(slf4j))._1
    val all    = run(ready, Action.ShowOnly(Show.All), Action.SelectAll(true))._1
    val none   = run(all, Action.SelectAll(false))._1
    expect.all(
      ticked.selected == Set(guava),
      all.selected == Set(guava, junit),
      all.allSelected,
      none.selected.isEmpty
    )
  }

  pureTest("approving the ticked ones sends each once, and holds their buttons until it is done") {
    val ticked             = run(ready, Action.Toggle(junit), Action.Toggle(guava))._1
    val (sending, effects) = Panel.update(ticked, Action.ApproveSelected)
    val (twice, nothing)   = Panel.update(sending, Action.ApproveSelected)
    val (done, reload)     =
      Panel.update(sending, Action.Changed(List(guava, junit), "Approved 2 libraries.", Nil))
    expect.all(
      // The list's own order, not the order they were ticked in.
      effects == List(Effect.ApproveEach(List(guava, junit))),
      sending.pending == Set(guava, junit),
      !sending.selectable.contains(guava),
      twice == sending,
      nothing.isEmpty,
      done.pending.isEmpty,
      done.selected.isEmpty,
      done.notice == Some(Notice.Info("Approved 2 libraries.")),
      reload == List(Effect.LoadLibraries("", done.search), Effect.LoadApprovals)
    )
  }

  pureTest("a change the API refused is shown as a problem, with each reason") {
    val (state, _) = Panel.update(
      ready,
      Action.Changed(List(guava), "Approved 0 of 1 library:", List("guava: not an admin"))
    )
    expect(state.notice == Some(Notice.Problem("Approved 0 of 1 library: guava: not an admin")))
  }

  pureTest("a new list keeps only the ticks it still offers") {
    val ticked     = run(ready, Action.Toggle(guava), Action.Toggle(junit))._1
    val (typed, _) = Panel.update(ticked, Action.Typed("junit"))
    val narrowed   =
      Panel.update(typed, Action.LibrariesLoaded(typed.search, Right(listed.drop(2))))._1
    expect(narrowed.selected == Set(junit))
  }

  pureTest("revoking and retrying each ask for themselves, once at a time per library") {
    val (revoking, revoke) = Panel.update(ready, Action.Revoke(slf4j))
    val (_, blocked)       = Panel.update(revoking, Action.Retry(slf4j, "1.0"))
    val (_, retry)         = Panel.update(ready, Action.Retry(slf4j, "1.0"))
    expect.all(
      revoke == List(Effect.RevokeOne(slf4j)),
      blocked.isEmpty,
      retry == List(Effect.RetryOne(slf4j, "1.0"))
    )
  }

  pureTest("the API's answers decode, and its errors are what the person is told") {
    val unindexed = parse(
      """{"data":{"unindexedArtifacts":[{"groupId":"com.google.guava","artifactId":"guava",
        |"approved":false,"approvedBy":null,"consumerRepos":3,"versions":[
        |{"version":"33.0.0-jre","consumerRepos":3,"state":"FAILED","detail":"no sources jar"}]}]}}""".stripMargin
    ).toOption.get
    val refused = parse(
      """{"data":null,"errors":[{"message":"this is for an admin"}]}"""
    ).toOption.get
    val outdated = parse("""{"errors":[{"message":"PersistedQueryNotFound"}]}""").toOption.get
    val decoded  = Api
      .answer(unindexed)
      .flatMap(_.hcursor.get[List[Library]]("unindexedArtifacts").left.map(_.toString))
    expect.all(
      decoded == Right(
        List(
          Library(
            guava,
            approved = false,
            None,
            3,
            List(Version("33.0.0-jre", 3, VersionState.Failed, Some("no sources jar")))
          )
        )
      ),
      Api.answer(refused) == Left("this is for an admin"),
      Api.answer(outdated).left.exists(_.contains("reload"))
    )
  }

  pureTest("a query goes by its name and the api's hash for it, never by its text") {
    import horizon.queries.AdminQueries
    import io.circe.Json
    val hashes =
      AdminQueries.all.map(query => query.operationName -> s"hash-of-${query.operationName}")
    val catalog =
      Json.obj("queries" -> Json.obj(hashes.map((name, hash) => name -> Json.fromString(hash))*))
    val body  = Api.fromCatalog(catalog).flatMap(_.body(AdminQueries.ApproveArtifact, Json.obj()))
    val short = Api.fromCatalog(
      catalog.hcursor
        .downField("queries")
        .withFocus(_.mapObject(_.remove("AdminApproveArtifact")))
        .top
        .get
    )
    expect.all(
      body.map(
        _.hcursor.downField("extensions").downField("persistedQuery").get[String]("sha256Hash")
      ) ==
        Right(Right("hash-of-AdminApproveArtifact")),
      body.exists(_.hcursor.downField("query").failed),
      short.left.exists(_.contains("AdminApproveArtifact")),
      Api.fromCatalog(Json.obj()).isLeft
    )
  }
}
