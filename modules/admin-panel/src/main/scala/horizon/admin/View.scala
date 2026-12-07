package horizon.admin

import org.scalajs.dom

/** Builds DOM nodes; text is always a text node, never parsed as markup. */
private[admin] object Html {

  type Child = dom.Node | String

  def el(tag: String, classes: String = "")(children: Child*): dom.HTMLElement = {
    val element = dom.document.createElement(tag).asInstanceOf[dom.HTMLElement]
    if classes.nonEmpty then element.className = classes
    children.foreach {
      case text: String => element.append(dom.document.createTextNode(text))
      case node         => element.append(node.asInstanceOf[dom.Node])
    }
    element
  }

  def button(label: Child, classes: String = "", enabled: Boolean = true)(
      onClick: => Unit
  ): dom.HTMLButtonElement = {
    val element = el("button", classes)(label).asInstanceOf[dom.HTMLButtonElement]
    element.`type` = "button"
    element.disabled = !enabled
    element.addEventListener("click", (_: dom.Event) => onClick)
    element
  }

  def checkbox(checked: Boolean, enabled: Boolean, label: String)(
      onChange: Boolean => Unit
  ): dom.HTMLInputElement = {
    val element = dom.document.createElement("input").asInstanceOf[dom.HTMLInputElement]
    element.`type` = "checkbox"
    element.checked = checked
    element.disabled = !enabled
    element.setAttribute("aria-label", label)
    element.addEventListener("change", (_: dom.Event) => onChange(element.checked))
    element
  }

  def pressed(element: dom.Element, on: Boolean): Unit =
    element.setAttribute("aria-pressed", on.toString)

  def hidden(element: dom.Element, hide: Boolean): Unit =
    if hide then element.setAttribute("hidden", "") else element.removeAttribute("hidden")
}

/** The page: its fixed parts built once by [[View.mount]], and [[render]] bringing them in
  * line with a [[State]]. The lists are drawn anew on every render; the search box is the
  * person's own and is never written to, so typing in it is never interrupted.
  */
final class View private (
    who: dom.HTMLElement,
    tabs: List[(Tab, dom.HTMLButtonElement)],
    notice: dom.HTMLElement,
    noticeText: dom.HTMLElement,
    librariesSection: dom.HTMLElement,
    shows: List[(Show, dom.HTMLButtonElement)],
    approveSelected: dom.HTMLButtonElement,
    libraries: dom.HTMLElement,
    approvalsSection: dom.HTMLElement,
    approvals: dom.HTMLElement,
    dispatch: Action => Unit
) {
  import Html.*

  def render(state: State): Unit = {
    who.textContent = state.login match {
      case Remote.Loaded(login)   => s"Signed in as $login"
      case Remote.Failed(message) => message
      case Remote.Loading         => ""
    }
    tabs.foreach((tab, button) => pressed(button, tab == state.tab))
    tabs.collectFirst { case (Tab.Approvals, button) => button }.foreach { button =>
      button.textContent =
        state.approvals.toOption.fold("Approved")(all => s"Approved (${all.size})")
    }
    hidden(librariesSection, state.tab != Tab.Libraries)
    hidden(approvalsSection, state.tab != Tab.Approvals)

    state.notice match {
      case None =>
        hidden(notice, true)
      case Some(shown) =>
        hidden(notice, false)
        notice.className = shown match {
          case Notice.Info(_)    => "notice"
          case Notice.Problem(_) => "notice problem"
        }
        noticeText.textContent = shown match {
          case Notice.Info(text)    => text
          case Notice.Problem(text) => text
        }
    }

    shows.foreach((show, button) => pressed(button, show == state.show))
    val chosen = state.selected.size
    approveSelected.textContent =
      if chosen == 0 then "Approve selected"
      else s"Approve ${Loop.plural(chosen, "library", "libraries")}"
    approveSelected.disabled = chosen == 0

    libraries.replaceChildren(librariesContent(state))
    approvals.replaceChildren(approvalsContent(state))
  }

  private def librariesContent(state: State): dom.Node =
    state.libraries match {
      case Remote.Loading         => el("p", "quiet")("Loading…")
      case Remote.Failed(message) => el("p", "problem")(message)
      case Remote.Loaded(_)       =>
        val shown = state.shown
        if shown.isEmpty then
          el("p", "quiet")(
            if state.query.trim.nonEmpty then s"No library matching “${state.query.trim}”."
            else if state.show == Show.All then "Every library indexed code uses is indexed."
            else s"None to show under “${state.show.label}”."
          )
        else
          el("table")(
            el("thead")(
              el("tr")(
                el("th", "pick")(
                  checkbox(state.allSelected, state.selectable.nonEmpty, "Select every one shown")(
                    all => dispatch(Action.SelectAll(all))
                  )
                ),
                sortable("Library", Order.Name, state.order),
                sortable("Used by", Order.MostUsed, state.order),
                el("th")("Versions"),
                el("th")()
              )
            ),
            el("tbody")(shown.map(library => row(state, library))*)
          )
    }

  private def sortable(label: String, order: Order, current: Order): dom.Node = {
    val header = el("th")(button(label, "sort")(dispatch(Action.SortBy(order))))
    // Names read A to Z; use counts from the most.
    val direction = order match {
      case Order.Name     => "ascending"
      case Order.MostUsed => "descending"
    }
    header.setAttribute("aria-sort", if order == current then direction else "none")
    header
  }

  private def row(state: State, library: Library): dom.Node = {
    val coordinates = library.coordinates
    val pending     = state.pending.contains(coordinates)
    el("tr", if pending then "pending" else "")(
      el("td", "pick")(
        checkbox(
          state.selected.contains(coordinates),
          state.selectable.contains(coordinates),
          s"Select ${coordinates.render}"
        )(_ => dispatch(Action.Toggle(coordinates)))
      ),
      el("td", "library")(
        el("span", "group")(s"${coordinates.groupId}:"),
        el("span", "artifact")(coordinates.artifactId),
        library.approvedBy.fold[Html.Child]("")(by => el("span", "approved")(s"approved by $by"))
      ),
      el("td", "count")(Loop.plural(library.consumerRepos, "repo", "repos")),
      el("td")(el("div", "versions")(library.versions.map(version(state, library, _))*)),
      el("td", "act")(
        if library.approved then
          button("Revoke", "", enabled = !pending)(dispatch(Action.Revoke(coordinates)))
        else
          button("Approve", "primary", enabled = !pending)(
            dispatch(Action.Approve(List(coordinates)))
          )
      )
    )
  }

  private def version(state: State, library: Library, version: Version): dom.Node = {
    val coordinates = library.coordinates
    val chip        = el("div", s"version ${version.state.wireName.toLowerCase}")(
      el("span", "number")(version.version),
      el("span", "state")(version.state.label),
      el("span", "uses")(Loop.plural(version.consumerRepos, "repo", "repos"))
    )
    if version.state.retriable then
      chip.append(
        button("Retry", "small", enabled = !state.pending.contains(coordinates))(
          dispatch(Action.Retry(coordinates, version.version))
        )
      )
    version.detail.foreach(detail => chip.append(el("div", "detail")(detail)))
    chip
  }

  private def approvalsContent(state: State): dom.Node =
    state.approvals match {
      case Remote.Loading           => el("p", "quiet")("Loading…")
      case Remote.Failed(message)   => el("p", "problem")(message)
      case Remote.Loaded(Nil)       => el("p", "quiet")("No library is approved yet.")
      case Remote.Loaded(approvals) =>
        el("table")(
          el("thead")(
            el("tr")(el("th")("Library"), el("th")("Approved by"), el("th")("Since"), el("th")())
          ),
          el("tbody")(approvals.sortBy(_.coordinates.render).map { approval =>
            val coordinates = approval.coordinates
            el("tr", if state.pending.contains(coordinates) then "pending" else "")(
              el("td", "library")(
                el("span", "group")(s"${coordinates.groupId}:"),
                el("span", "artifact")(coordinates.artifactId)
              ),
              el("td")(approval.approvedBy),
              el("td", "when")(View.day(approval.approvedAt)),
              el("td", "act")(
                button("Revoke", "", enabled = !state.pending.contains(coordinates))(
                  dispatch(Action.Revoke(coordinates))
                )
              )
            )
          }*)
        )
    }
}

object View {
  import Html.*

  /** Draws the fixed parts into `root`, replacing whatever it held. */
  def mount(root: dom.Element)(dispatch: Action => Unit): View = {
    val who  = el("span", "who")()
    val home = el("a")("Horizon").asInstanceOf[dom.HTMLAnchorElement]
    home.href = "/"

    val tabs = List(Tab.Libraries -> "Libraries to index", Tab.Approvals -> "Approved").map {
      (tab, label) => tab -> button(label, "tab")(dispatch(Action.OpenTab(tab)))
    }

    val noticeText = el("span")()
    val notice     =
      el("div", "notice")(noticeText, button("Dismiss", "small")(dispatch(Action.Dismiss)))
    notice.setAttribute("role", "status")

    val search = dom.document.createElement("input").asInstanceOf[dom.HTMLInputElement]
    search.`type` = "search"
    search.placeholder = "Filter by group or artifact"
    search.setAttribute("aria-label", "Filter by group or artifact")
    search.addEventListener("input", (_: dom.Event) => dispatch(Action.Typed(search.value)))

    val shows = Show.values.toList.map(show =>
      show -> button(show.label, "segment")(dispatch(Action.ShowOnly(show)))
    )
    val approveSelected = button("Approve selected", "primary")(dispatch(Action.ApproveSelected))

    val libraries        = el("div", "list")()
    val librariesSection = el("section")(
      el("p", "lede")(
        "Libraries that indexed code uses and that no index provides, most used first. ",
        "Approving one has every version in use indexed from its sources, now and later."
      ),
      el("div", "toolbar")(
        search,
        el("div", "segmented")(shows.map(_._2)*),
        approveSelected
      ),
      libraries
    )

    val approvals        = el("div", "list")()
    val approvalsSection = el("section")(
      el("p", "lede")(
        "Standing approvals. Revoking one stops new versions from being indexed; ",
        "what is already indexed stays."
      ),
      approvals
    )

    root.replaceChildren(
      el("header")(el("h1")(home, " admin"), who),
      el("nav", "tabs")(tabs.map(_._2)*),
      notice,
      librariesSection,
      approvalsSection
    )

    new View(
      who,
      tabs,
      notice,
      noticeText,
      librariesSection,
      shows,
      approveSelected,
      libraries,
      approvalsSection,
      approvals,
      dispatch
    )
  }

  /** The day of an ISO-8601 instant, which is all a list of approvals needs. */
  private[admin] def day(instant: String): String = instant.takeWhile(_ != 'T')
}
