package horizon.admin

import scala.concurrent.duration.*

/** The panel's two lists. */
enum Tab {
  case Libraries
  case Approvals
}

/** Which libraries the list shows, of those the API answered with. Apart from `All`, the
  * filters split the list: a version fails only once its library is approved, so an
  * "approved" filter would hold every failed library too.
  */
enum Show(val label: String) {
  case All         extends Show("All")
  case NotApproved extends Show("Not approved")
  case InProgress  extends Show("In progress")
  case Failed      extends Show("Failed")

  def admits(library: Library): Boolean = this match {
    case All         => true
    case NotApproved => !library.approved
    case InProgress  => library.approved && !library.failed
    case Failed      => library.failed
  }
}

enum Order {
  case MostUsed
  case Name
}

enum Notice {
  case Info(text: String)
  case Problem(text: String)
}

/** Everything the page shows. `search` numbers the newest search asked for, so the answer
  * to an older one, arriving late, is dropped instead of overwriting a newer list.
  * `pending` is the libraries a change is being sent for, whose buttons wait for it.
  */
final case class State(
    login: Remote[String],
    tab: Tab,
    query: String,
    search: Int,
    show: Show,
    order: Order,
    libraries: Remote[List[Library]],
    approvals: Remote[List[Approval]],
    selected: Set[Coordinates],
    pending: Set[Coordinates],
    notice: Option[Notice]
) {

  /** The libraries in the list, filtered and in order. */
  def shown: List[Library] = {
    val admitted = libraries.toOption.getOrElse(Nil).filter(show.admits)
    order match {
      // The API's own order: the most used first.
      case Order.MostUsed => admitted
      case Order.Name     => admitted.sortBy(_.coordinates.render)
    }
  }

  /** What a tick can select: a shown library that is not approved yet. */
  def selectable: List[Coordinates] =
    shown.filterNot(_.approved).map(_.coordinates).filterNot(pending.contains)

  def allSelected: Boolean = selectable.nonEmpty && selectable.forall(selected.contains)
}

/** What happened: something the person did, or an answer from the API. */
enum Action {
  case SignedIn(login: Either[String, String])
  case OpenTab(tab: Tab)
  case Typed(query: String)
  case SearchDue(search: Int)
  case LibrariesLoaded(search: Int, answer: Either[String, List[Library]])
  case ApprovalsLoaded(answer: Either[String, List[Approval]])
  case ShowOnly(show: Show)
  case SortBy(order: Order)
  case Toggle(library: Coordinates)
  case SelectAll(selected: Boolean)
  case Approve(libraries: List[Coordinates])

  /** Every ticked library, shown under the current filter or not: the button counts them all. */
  case ApproveSelected
  case Revoke(library: Coordinates)
  case Retry(library: Coordinates, version: String)

  /** A change was sent: `failures` are the ones the API refused, each with its reason. */
  case Changed(libraries: List[Coordinates], summary: String, failures: List[String])
  case Dismiss
}

/** What the page asks of the world, each answered with an [[Action]] ([[Loop]]). */
enum Effect {
  case LoadViewer
  case After(delay: FiniteDuration, action: Action)
  case LoadLibraries(query: String, search: Int)
  case LoadApprovals
  case ApproveEach(libraries: List[Coordinates])
  case RevokeOne(library: Coordinates)
  case RetryOne(library: Coordinates, version: String)
}

/** The panel's whole behavior, as a function from what happened to what is shown and what
  * to do next. No DOM and no requests in here: [[View]] draws a `State`, [[Loop]] runs the
  * effects.
  */
object Panel {

  /** How long typing has to pause before the list is asked for again. */
  val SearchPause: FiniteDuration = 250.millis

  /** As many libraries as the API gives (its own cap): the list is the work queue. */
  val First: Int = 500

  val initial: (State, List[Effect]) =
    (
      State(
        login = Remote.Loading,
        tab = Tab.Libraries,
        query = "",
        search = 0,
        show = Show.NotApproved,
        order = Order.MostUsed,
        libraries = Remote.Loading,
        approvals = Remote.Loading,
        selected = Set.empty,
        pending = Set.empty,
        notice = None
      ),
      List(Effect.LoadViewer, Effect.LoadLibraries("", 0), Effect.LoadApprovals)
    )

  def update(state: State, action: Action): (State, List[Effect]) =
    action match {
      case Action.SignedIn(login) =>
        (state.copy(login = login.fold(Remote.Failed(_), Remote.Loaded(_))), Nil)

      case Action.OpenTab(tab) =>
        (state.copy(tab = tab), Nil)

      case Action.Typed(query) =>
        val search = state.search + 1
        (
          state.copy(query = query, search = search),
          List(Effect.After(SearchPause, Action.SearchDue(search)))
        )

      case Action.SearchDue(search) =>
        if search == state.search then (state, List(Effect.LoadLibraries(state.query, search)))
        else (state, Nil)

      case Action.LibrariesLoaded(search, answer) =>
        if search != state.search then (state, Nil)
        else
          answer match {
            case Left(message) =>
              (state.copy(libraries = Remote.Failed(message)), Nil)
            case Right(libraries) =>
              // A selection outlives a search only for what the new list still offers.
              val offered = libraries.filterNot(_.approved).map(_.coordinates).toSet
              (
                state.copy(
                  libraries = Remote.Loaded(libraries),
                  selected = state.selected.intersect(offered)
                ),
                Nil
              )
          }

      case Action.ApprovalsLoaded(answer) =>
        (state.copy(approvals = answer.fold(Remote.Failed(_), Remote.Loaded(_))), Nil)

      case Action.ShowOnly(show) =>
        (state.copy(show = show), Nil)

      case Action.SortBy(order) =>
        (state.copy(order = order), Nil)

      case Action.Toggle(library) =>
        val selected =
          if state.selected.contains(library) then state.selected - library
          else if state.selectable.contains(library) then state.selected + library
          else state.selected
        (state.copy(selected = selected), Nil)

      case Action.SelectAll(true) =>
        (state.copy(selected = state.selected ++ state.selectable), Nil)

      case Action.SelectAll(false) =>
        (state.copy(selected = state.selected -- state.selectable), Nil)

      case Action.Approve(libraries) =>
        val sending = libraries.distinct.filterNot(state.pending.contains)
        if sending.isEmpty then (state, Nil)
        else
          (
            state.copy(pending = state.pending ++ sending, notice = None),
            List(Effect.ApproveEach(sending))
          )

      case Action.ApproveSelected =>
        val ticked = state.libraries.toOption
          .getOrElse(Nil)
          .map(_.coordinates)
          .filter(state.selected.contains)
        update(state, Action.Approve(ticked))

      case Action.Revoke(library) =>
        if state.pending.contains(library) then (state, Nil)
        else
          (
            state.copy(pending = state.pending + library, notice = None),
            List(Effect.RevokeOne(library))
          )

      case Action.Retry(library, version) =>
        if state.pending.contains(library) then (state, Nil)
        else
          (
            state.copy(pending = state.pending + library, notice = None),
            List(Effect.RetryOne(library, version))
          )

      case Action.Changed(libraries, summary, failures) =>
        // Both lists may have moved: ask again, as a new search so nothing older lands.
        val search = state.search + 1
        (
          state.copy(
            pending = state.pending -- libraries,
            selected = state.selected -- libraries,
            search = search,
            notice = Some(
              if failures.isEmpty then Notice.Info(summary)
              else Notice.Problem((summary :: failures).mkString(" "))
            )
          ),
          List(Effect.LoadLibraries(state.query, search), Effect.LoadApprovals)
        )

      case Action.Dismiss =>
        (state.copy(notice = None), Nil)
    }
}
