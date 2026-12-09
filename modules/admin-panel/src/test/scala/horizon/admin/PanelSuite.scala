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

  private val jvmBuild = Coordinates("org.typelevel", "cats-effect_3")
  private val jsBuild  = Coordinates("org.typelevel", "cats-effect_sjs1_3")
  private val kernel   = Coordinates("org.typelevel", "cats-effect-kernel_3")

  /** The library an artifact is a build of, as the API says it: by its base name. */
  private def name(of: Coordinates, base: Option[String]): LibraryName =
    LibraryName.of(of, base)

  private def library(
      of: Coordinates,
      uses: Int,
      approved: Boolean,
      state: VersionState,
      base: Option[String] = None
  ) =
    Library(
      of,
      name(of, base),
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
    val ticked =
      run(ready, Action.Select(List(guava), true), Action.Select(List(slf4j), true))._1
    val unticked = run(ticked, Action.Select(List(guava), false))._1
    val all      = run(ready, Action.ShowOnly(Show.All), Action.SelectAll(true))._1
    val none     = run(all, Action.SelectAll(false))._1
    expect.all(
      ticked.selected == Set(guava),
      unticked.selected.isEmpty,
      all.selected == Set(guava, junit),
      all.allSelected,
      none.selected.isEmpty
    )
  }

  pureTest("approving the ticked ones sends each once, and holds their buttons until it is done") {
    val ticked =
      run(ready, Action.Select(List(junit), true), Action.Select(List(guava), true))._1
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
    val ticked     = run(ready, Action.Select(List(guava, junit), true))._1
    val (typed, _) = Panel.update(ticked, Action.Typed("junit"))
    val narrowed   =
      Panel.update(typed, Action.LibrariesLoaded(typed.search, Right(listed.drop(2))))._1
    expect(narrowed.selected == Set(junit))
  }

  pureTest("revoking and retrying each ask for themselves, once at a time per library") {
    val (revoking, revoke) = Panel.update(ready, Action.Revoke(List(slf4j)))
    val (_, blocked)       = Panel.update(revoking, Action.Retry(slf4j, "1.0"))
    val (_, retry)         = Panel.update(ready, Action.Retry(slf4j, "1.0"))
    expect.all(
      revoke == List(Effect.RevokeEach(List(slf4j))),
      blocked.isEmpty,
      retry == List(Effect.RetryOne(slf4j, "1.0"))
    )
  }

  // ADR 0052: a library's builds are one line.

  private val builds: List[Library] =
    List(
      library(jvmBuild, 4, approved = false, VersionState.NotApproved, Some("cats-effect")),
      library(guava, 3, approved = false, VersionState.NotApproved),
      library(kernel, 2, approved = false, VersionState.NotApproved, Some("cats-effect-kernel")),
      library(jsBuild, 1, approved = false, VersionState.NotApproved, Some("cats-effect"))
    )

  private def approval(of: Coordinates, base: String, by: String, at: String): Approval =
    Approval(of, name(of, Some(base)), by, at)

  private val grouped: State = {
    val (start, _)  = Panel.initial
    val (loaded, _) = Panel.update(start, Action.LibrariesLoaded(0, Right(builds)))
    Panel
      .update(
        loaded,
        Action.ApprovalsLoaded(
          Right(
            List(
              approval(jsBuild, "cats-effect", "octocat", "2026-12-09T10:00:00Z"),
              approval(jvmBuild, "cats-effect", "hubot", "2026-12-08T10:00:00Z"),
              approval(
                Coordinates("org.typelevel", "cats-effect_2.13"),
                "cats-effect",
                "octocat",
                "2026-12-09T10:00:00Z"
              )
            )
          )
        )
      )
      ._1
  }

  pureTest("the builds of one library are one line, where its most used build stands") {
    val lines  = grouped.lines
    val byName = run(grouped, Action.SortBy(Order.Name))._1.lines
    expect.all(
      lines.map(_.library.render) ==
        List(
          "org.typelevel:cats-effect",
          "com.google.guava:guava",
          "org.typelevel:cats-effect-kernel"
        ),
      // A longer name that starts the same way is another library: the API says so.
      lines.map(_.coordinates) == List(List(jvmBuild, jsBuild), List(guava), List(kernel)),
      lines.map(_.consumerRepos) == List(4, 3, 2),
      LibraryName.suffix(lines.head.library, jsBuild) == "_sjs1_3",
      LibraryName.suffix(lines(1).library, guava) == "",
      byName.map(_.library.name) == List("guava", "cats-effect", "cats-effect-kernel")
    )
  }

  pureTest("a line's tick and its approval are for every build it holds") {
    val line               = grouped.lines.head
    val (ticked, _)        = Panel.update(grouped, Action.Select(line.coordinates, true))
    val (sending, effects) = Panel.update(ticked, Action.ApproveSelected)
    // One build approved, the other not yet: the line still offers the one that is left.
    val half = Panel
      .update(
        grouped,
        Action.LibrariesLoaded(
          0,
          Right(
            builds.map(build =>
              if build.coordinates == jvmBuild then build.copy(approved = true) else build
            )
          )
        )
      )
      ._1
    expect.all(
      ticked.selected == Set(jvmBuild, jsBuild),
      // Two artifacts ticked, one library to approve.
      ticked.selectedLibraries == 1,
      effects == List(Effect.ApproveEach(List(jvmBuild, jsBuild))),
      sending.pending == Set(jvmBuild, jsBuild),
      // Under "not approved" the line holds the build that is left, where that build stands.
      half.lines.map(_.library.name) == List("guava", "cats-effect-kernel", "cats-effect"),
      half.lines.last.coordinates == List(jsBuild),
      run(half, Action.ShowOnly(Show.All))._1.lines.head.unapproved == List(jsBuild)
    )
  }

  pureTest("the approvals are a line per library, revoked whole or a build at a time") {
    val lines            = grouped.approvalLines
    val all              = grouped.approvalsOf(LibraryBuilds(lines.head.library, Nil))
    val (whole, effects) = Panel.update(grouped, Action.Revoke(lines.head.coordinates))
    val (_, one)         = Panel.update(grouped, Action.Revoke(List(jsBuild)))
    // A build whose change is already on its way is not sent again with the others.
    val (_, rest) = Panel.update(
      Panel.update(grouped, Action.Revoke(List(jsBuild)))._1,
      Action.Revoke(lines.head.coordinates)
    )
    expect.all(
      lines.map(_.library.render) == List("org.typelevel:cats-effect"),
      lines.head.coordinates.map(_.artifactId) ==
        List("cats-effect_2.13", "cats-effect_3", "cats-effect_sjs1_3"),
      lines.head.approvedBy == List("hubot", "octocat"),
      lines.head.since == "2026-12-08T10:00:00Z",
      // From the other list, a library is revoked with the builds nothing uses too.
      all.toSet == lines.head.coordinates.toSet,
      effects == List(Effect.RevokeEach(lines.head.coordinates)),
      whole.pending == lines.head.coordinates.toSet,
      one == List(Effect.RevokeEach(List(jsBuild))),
      rest == List(Effect.RevokeEach(lines.head.coordinates.filterNot(_ == jsBuild)))
    )
  }

  pureTest("what revoking came to names one artifact and counts a library's builds") {
    type Results = List[(Coordinates, Either[String, Boolean])]
    val both: Results = List(jvmBuild -> Right(true), jsBuild -> Right(true))
    val some: Results =
      List(jvmBuild -> Right(true), jsBuild -> Left("not an admin"), kernel -> Right(false))
    expect.all(
      Loop.revoked(List(guava -> Right(true))) == "Revoked com.google.guava:guava.",
      Loop.revoked(List(guava -> Right(false))) == "com.google.guava:guava was not approved.",
      Loop.failures(List(guava -> Left("not an admin"))) == List("not an admin"),
      Loop.revoked(both) == "Revoked 2 approvals.",
      Loop.failures(both).isEmpty,
      Loop.revoked(some) == "Revoked 1 of 3 approvals:",
      Loop.failures(some) == List(
        "org.typelevel:cats-effect_sjs1_3: not an admin",
        "org.typelevel:cats-effect-kernel_3 was not approved."
      )
    )
  }

  pureTest("the API's answers decode, and its errors are what the person is told") {
    val unindexed = parse(
      """{"data":{"unindexedArtifacts":[{"groupId":"com.google.guava","artifactId":"guava",
        |"baseArtifactId":null,"approved":false,"approvedBy":null,"consumerRepos":3,"versions":[
        |{"version":"33.0.0-jre","consumerRepos":3,"state":"FAILED","detail":"no sources jar"}]},
        |{"groupId":"org.typelevel","artifactId":"cats-effect_sjs1_3","baseArtifactId":"cats-effect",
        |"approved":true,"approvedBy":"octocat","consumerRepos":1,"versions":[]}]}}""".stripMargin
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
            LibraryName("com.google.guava", "guava"),
            approved = false,
            None,
            3,
            List(Version("33.0.0-jre", 3, VersionState.Failed, Some("no sources jar")))
          ),
          Library(
            jsBuild,
            LibraryName("org.typelevel", "cats-effect"),
            approved = true,
            Some("octocat"),
            1,
            Nil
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
